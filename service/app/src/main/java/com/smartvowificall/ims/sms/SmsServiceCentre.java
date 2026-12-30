package com.smartvowificall.ims.sms;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Per-send data only. The IMS service identity and RP address are distinct. */
public final class SmsServiceCentre {
  public final String address;
  public final String psi;
  public SmsServiceCentre(String address, String psi) {
    this.address = address;
    this.psi = psi;
  }
  @Override public String toString() { return "SmsServiceCentre[redacted]"; }
  public static boolean needsAddress(String value) {
    return value == null || value.isEmpty() || "00".equals(value);
  }
  private static final Pattern AT=Pattern.compile("\"(\\+?[0-9]{3,20})\"\\s*,\\s*(129|145)");
  public static String normalize(String value) {
    if(value==null)return "";
    String text=value.trim();
    if(text.matches("\\+?[0-9]{3,20}"))return text;
    Matcher m=AT.matcher(text);
    if(!m.matches())return "";
    String number=m.group(1);
    if("145".equals(m.group(2)))return number.startsWith("+")?number:"+"+number;
    return number.startsWith("+")?"":number;
  }
}
