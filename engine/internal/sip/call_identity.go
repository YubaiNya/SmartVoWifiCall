package sip

import (
	"errors"
	"strings"
)

// RFC 3966 local numbers (including service codes) need a domain context.
// Use the selected subscription's home IMS domain, never a guessed country prefix.
func dialTarget(recipient, homeDomain string) (string, error) {
	if strings.HasPrefix(recipient, "sip:") {
		if strings.ContainsAny(recipient, "\r\n\t <>") {
			return "", errors.New("CALL_TARGET_INVALID")
		}
		return recipient, nil
	}
	number := strings.TrimPrefix(recipient, "tel:")
	digits := strings.TrimPrefix(number, "+")
	if len(digits) == 0 || len(digits) > 20 {
		return "", errors.New("CALL_TARGET_INVALID")
	}
	for _, d := range digits {
		if d < '0' || d > '9' {
			return "", errors.New("CALL_TARGET_INVALID")
		}
	}
	if strings.HasPrefix(number, "+") {
		return "tel:" + number, nil
	}
	if homeDomain == "" || strings.ContainsAny(homeDomain, "\r\n\t <>;@/\\") {
		return "", errors.New("CALL_CONTEXT_REQUIRED")
	}
	return "tel:" + number + ";phone-context=" + homeDomain, nil
}

const mmtelService = "urn:urn-7:3gpp-service.ims.icsi.mmtel"
const mmtelFeature = ";+g.3gpp.icsi-ref=\"urn%3Aurn-7%3A3gpp-service.ims.icsi.mmtel\""
