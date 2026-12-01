package ipsec

import (
	"bytes"
	"encoding/binary"
	"errors"
	"fmt"
	"net"
	"sort"
	"time"
)

// Leave room for Child-SA ESP and NAT-T even on a 1280-byte IPv6 path.
const innerPacketBudget = 1160

type fragmentPart struct {
	offset int
	data   []byte
}
type fragmentSet struct {
	created  time.Time
	total    int
	parts    []fragmentPart
	rejected bool
}

func (t *Tunnel) sendUDPIP(src, dst net.IP, proto byte, payload []byte, sa *SA, tr PacketTransport) error {
	header := 20
	if src.To4() == nil {
		header = 40
	}
	if len(payload) > 65535-header {
		return errors.New("TUNNEL_DATAGRAM_TOO_LARGE")
	}
	id := t.ipID.Add(1)
	send := func(packet []byte, next byte) error {
		esp, err := sa.Encrypt(next, packet)
		if err != nil {
			return err
		}
		return tr.SendESP(esp)
	}
	if len(payload)+header <= innerPacketBudget {
		p, h := buildIP(src, dst, proto, uint16(id), payload)
		return send(p, h)
	}
	overhead := header
	if header == 40 {
		overhead += 8
	}
	chunk := (innerPacketBudget - overhead) / 8 * 8
	for off := 0; off < len(payload); off += chunk {
		end := off + chunk
		if end > len(payload) {
			end = len(payload)
		}
		more := end < len(payload)
		var packet []byte
		var next byte
		if header == 20 {
			packet = buildIPv4(src, dst, proto, uint16(id), payload[off:end])
			next = 4
			flags := uint16(off / 8)
			if more {
				flags |= 0x2000
			}
			binary.BigEndian.PutUint16(packet[6:8], flags)
			packet[10], packet[11] = 0, 0
			binary.BigEndian.PutUint16(packet[10:12], ipChecksum(packet[:20]))
		} else {
			frag := make([]byte, 8+end-off)
			frag[0] = proto
			flags := uint16(off)
			if more {
				flags |= 1
			}
			binary.BigEndian.PutUint16(frag[2:4], flags)
			binary.BigEndian.PutUint32(frag[4:8], id)
			copy(frag[8:], payload[off:end])
			packet, next = buildIP(src, dst, 44, 0, frag)
		}
		if err := send(packet, next); err != nil {
			return err
		}
		t.txFragments.Add(1)
	}
	return nil
}

// Only called after Child-SA authentication; overlaps poison the whole assembly.
// Keep bounded state and expire incomplete/rejected assemblies without a polling timer.
func (t *Tunnel) reassemble(src, dst net.IP, proto byte, id uint32, offset int, more bool, data []byte) ([]byte, error) {
	t.rxFragments.Add(1)
	if len(data) == 0 || offset+len(data) > 65535 || (more && len(data)%8 != 0) {
		t.fragmentDrops.Add(1)
		return nil, errors.New("IP_FRAGMENT_INVALID")
	}
	if offset == 0 && !more {
		return data, nil
	}
	key := fmt.Sprintf("%s/%s/%d/%d", src, dst, proto, id)
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.fragments == nil {
		t.fragments = make(map[string]*fragmentSet)
	}
	for k, s := range t.fragments {
		if time.Since(s.created) > 30*time.Second {
			delete(t.fragments, k)
		}
	}
	s := t.fragments[key]
	if s == nil {
		if len(t.fragments) >= 8 {
			t.fragmentDrops.Add(1)
			return nil, errors.New("IP_FRAGMENT_LIMIT")
		}
		s = &fragmentSet{created: time.Now(), total: -1}
		t.fragments[key] = s
	}
	if s.rejected {
		return nil, errors.New("IP_FRAGMENT_REJECTED")
	}
	reject := func() ([]byte, error) {
		s.rejected = true
		s.parts = nil
		t.fragmentDrops.Add(1)
		return nil, errors.New("IP_FRAGMENT_OVERLAP")
	}
	end := offset + len(data)
	if s.total >= 0 && end > s.total {
		return reject()
	}
	if !more {
		if s.total >= 0 && s.total != end {
			return reject()
		}
		s.total = end
	}
	for _, p := range s.parts {
		if s.total >= 0 && p.offset+len(p.data) > s.total {
			return reject()
		}
		if p.offset == offset && bytes.Equal(p.data, data) {
			return nil, nil
		}
		if offset < p.offset+len(p.data) && end > p.offset {
			return reject()
		}
	}
	s.parts = append(s.parts, fragmentPart{offset, append([]byte(nil), data...)})
	if len(s.parts) > 128 {
		return reject()
	}
	sort.Slice(s.parts, func(i, j int) bool { return s.parts[i].offset < s.parts[j].offset })
	cursor := 0
	for _, p := range s.parts {
		if p.offset != cursor {
			return nil, nil
		}
		cursor += len(p.data)
	}
	if cursor != s.total {
		return nil, nil
	}
	body := make([]byte, s.total)
	for _, p := range s.parts {
		copy(body[p.offset:], p.data)
	}
	delete(t.fragments, key)
	t.rxReassembled.Add(1)
	return body, nil
}

func (t *Tunnel) Diagnostics() map[string]uint64 {
	return map[string]uint64{"txFragments": t.txFragments.Load(), "rxFragments": t.rxFragments.Load(), "rxReassembled": t.rxReassembled.Load(), "fragmentDrops": t.fragmentDrops.Load(), "unsupportedInnerProtocol": t.unsupportedInner.Load()}
}
