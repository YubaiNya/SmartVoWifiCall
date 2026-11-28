package sip

import (
	"strconv"
	"strings"
)

type clientTransaction struct {
	responses      chan *Message
	cseq           uint64
	method, callID string
}

func parseCSeq(value string) (uint64, string, bool) {
	fields := strings.Fields(value)
	if len(fields) != 2 {
		return 0, "", false
	}
	n, err := strconv.ParseUint(fields[0], 10, 31)
	return n, fields[1], err == nil
}

func (t *clientTransaction) matches(response *Message) bool {
	n, method, valid := parseCSeq(response.GetHeader("CSeq"))
	return valid && n == t.cseq && method == t.method && response.GetHeader("Call-ID") == t.callID
}
