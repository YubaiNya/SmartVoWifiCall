package com.smartvowificall.ims.root;

/**
 * Separates the carrier-config default IMS package from an explicit per-slot override.
 *
 * <p>Some carrier configs set {@code config_ims_package_override_string} (for example to
 * {@code com.google.android.ims}), and the framework exposes that default through the same
 * {@code getBoundImsServicePackage()} value as an explicit {@code setBoundImsServiceOverride()}
 * entry. Treating the default as a third-party override would refuse every slot whose carrier
 * config names an IMS package, so the default is masked to an empty value (the same meaning as
 * "no override"). An explicit override that differs from the default is still reported unchanged.
 */
public final class ImsCarrierOverride {
  public static final String KEY_IMS_PACKAGE = "config_ims_package_override_string";
  public static final String KEY_MMTEL_PACKAGE = "config_ims_mmtel_package_override_string";
  public static final String KEY_RCS_PACKAGE = "config_ims_rcs_package_override_string";

  private ImsCarrierOverride() {}

  /**
   * Carrier-config default package for a feature (0 = emergency MMTel, 1 = MMTel, 2 = RCS):
   * the feature-specific key first, then the generic key.
   */
  public static String carrierDefault(int feature, String generic, String mmtel, String rcs) {
    String specific = feature == 1 ? mmtel : feature == 2 ? rcs : null;
    if (specific != null && !specific.trim().isEmpty()) return specific.trim();
    return generic == null ? "" : generic.trim();
  }

  /**
   * Returns {@code effective} unless it is only the carrier-config default, in which case it is
   * reported as {@code ""} (no explicit override).
   */
  public static String explicitOverride(String effective, String carrierDefault) {
    if (effective == null) return "";
    String value = effective.trim();
    if (value.isEmpty()) return "";
    if (carrierDefault != null && carrierDefault.trim().equals(value)) return "";
    return value;
  }
}
