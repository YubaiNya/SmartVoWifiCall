package com.smartvowificall.ims.root;

/** Pure carrier-config default vs explicit override masking; no Android or device access. */
public final class ImsCarrierOverrideTest {
  private static int checks;
  private static void check(boolean value, String label) {
    checks++;
    if (!value) throw new AssertionError(label);
  }
  public static void main(String[] args) {
    check(ImsCarrierOverride.carrierDefault(1, "com.google.android.ims", null, null)
        .equals("com.google.android.ims"), "generic default applies to MMTel");
    check(ImsCarrierOverride.carrierDefault(0, "com.google.android.ims", null, null)
        .equals("com.google.android.ims"), "generic default applies to emergency MMTel");
    check(ImsCarrierOverride.carrierDefault(2, "com.google.android.ims", "", "com.example.rcs")
        .equals("com.example.rcs"), "RCS specific key wins over generic");
    check(ImsCarrierOverride.carrierDefault(1, "com.google.android.ims", "com.example.mmtel", "com.example.rcs")
        .equals("com.example.mmtel"), "MMTel specific key wins over generic");
    check(ImsCarrierOverride.carrierDefault(1, null, null, null).isEmpty(), "missing config means no default");
    check(ImsCarrierOverride.carrierDefault(1, "  ", " ", null).isEmpty(), "blank default is empty");

    check(ImsCarrierOverride.explicitOverride("com.google.android.ims", "com.google.android.ims").isEmpty(),
        "carrier default is not an explicit override");
    check(ImsCarrierOverride.explicitOverride("com.other.ims", "com.google.android.ims")
        .equals("com.other.ims"), "different package is still an explicit override");
    check(ImsCarrierOverride.explicitOverride("com.other.ims", "").equals("com.other.ims"),
        "unknown default keeps strict override detection");
    check(ImsCarrierOverride.explicitOverride("com.other.ims", null).equals("com.other.ims"),
        "missing carrier config keeps strict override detection");
    check(ImsCarrierOverride.explicitOverride("", "com.google.android.ims").isEmpty(),
        "empty effective stays empty");
    check(ImsCarrierOverride.explicitOverride(null, "com.google.android.ims").isEmpty(),
        "null effective stays empty");
    check(ImsCarrierOverride.explicitOverride("com.smartvowificall.ims", "com.google.android.ims")
        .equals("com.smartvowificall.ims"), "own package remains visible to callers");
    System.out.println("PASS " + checks + " carrier IMS default/override masking assertions.");
  }
}
