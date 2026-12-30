package com.smartvowificall.ims.engine;

import java.util.Arrays;

/** Only known machine codes may cross from remote errors into diagnostics/UI. */
public final class CallFailure {
  private CallFailure() {}
  public static String smsCode(String message) {
    if ("SIP_TX_TIMEOUT".equals(message)) return "SMS_SUBMIT_UNKNOWN";
    if (message != null && (message.matches("SMS_SIP_[3-6][0-9]{2}|SMS_SIP_(401|407)_NO_CHALLENGE|SMS_RP_ERROR_[0-9]{1,3}")
        || Arrays.asList("IMS_NOT_REGISTERED", "SMS_RP_TIMEOUT", "SMS_SMSC_REQUIRED", "SMS_SMSC_INVALID",
            "SMS_SMSC_UNAVAILABLE", "SMS_BINDING_CHANGED", "SMS_TPDU_INVALID", "SMS_BUSY", "SMS_PSI_INVALID",
            "SMS_PROTECTION_REQUIRED", "SMS_SUBMIT_UNKNOWN").contains(message))) return message;
    return "SMS_SUBMIT_FAILED";
  }
  public static String safeRemote(String message, long rpcCode) {
    if (message != null && message.startsWith("SMS_") && message.equals(smsCode(message))) return message;
    if (message != null && (message.matches("SIP_INVITE_[3-6][0-9]{2}")
        || Arrays.asList("IMS_NOT_REGISTERED", "CALL_ALREADY_ACTIVE", "SIP_TX_TIMEOUT",
            "CALL_NOT_FOUND", "STALE_BINDING").contains(message))) return message;
    return "RPC_" + rpcCode;
  }
  public static String terminalCode(String reason) {
    return reason != null && reason.matches("SIP_[3-6][0-9]{2}")
        ? "SIP_INVITE_" + reason.substring(4) : "";
  }
  public static int sipStatus(String code) {
    return code != null && code.matches("SIP_INVITE_[3-6][0-9]{2}")
        ? Integer.parseInt(code.substring(11)) : 0;
  }
}
