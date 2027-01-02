package ikev2

import "strings"

// IsInitRejected reports whether an IKE_SA_INIT request was answered with error notifies instead
// of SA/KE/NONCE. That is a refusal by this responder address, not necessarily by the carrier:
// other addresses in the same ePDG DNS RRset may still accept the identical request.
func IsInitRejected(err error) bool {
	return err != nil && strings.HasPrefix(err.Error(), "IKE_SA_INIT_REJECTED_NOTIFIES_")
}
