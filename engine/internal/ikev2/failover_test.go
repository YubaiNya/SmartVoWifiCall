package ikev2

import (
	"errors"
	"strings"
	"testing"
)

func TestIsInitRejectedOnlyMatchesInitErrorNotifies(t *testing.T) {
	err := runInitChallenges(t, [][]Payload{rejectInit()}, func(int, Header, []Payload) {})
	if !IsInitRejected(err) {
		t.Fatalf("IKE_SA_INIT error notify must be classified as address rejection: %v", err)
	}
	if IsInitRejected(nil) {
		t.Fatal("nil error is not an IKE_SA_INIT rejection")
	}
	for _, other := range []error{
		errors.New("IKE_RESPONSE_TIMEOUT"),
		errors.New("IKE_AUTH_FINAL_REJECTED_NOTIFIES_[24]"),
		errors.New("EPDG_NO_PCSCF"),
	} {
		if IsInitRejected(other) {
			t.Fatalf("%v must not trigger ePDG address failover", other)
		}
	}
	if !strings.HasPrefix(err.Error(), "IKE_SA_INIT_REJECTED_NOTIFIES_") {
		t.Fatalf("fixture error changed: %v", err)
	}
}
