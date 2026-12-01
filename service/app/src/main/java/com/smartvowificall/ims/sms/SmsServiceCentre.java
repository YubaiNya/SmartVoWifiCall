package com.smartvowificall.ims.sms;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Read-only normalization of the plain or +CSCA address returned by the modem. */
public final class SmsServiceCentre {
  private SmsServiceCentre() {}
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
