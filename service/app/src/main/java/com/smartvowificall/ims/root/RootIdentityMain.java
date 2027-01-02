package com.smartvowificall.ims.root;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.os.IBinder;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.Process;
import android.system.Os;
import android.telephony.CarrierConfigManager;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import com.smartvowificall.ims.clash.ClashConfig;
import com.smartvowificall.ims.network.InterfaceSnapshot;
import com.smartvowificall.ims.network.TunEgress;
import com.smartvowificall.ims.policy.PolicyEngine;
import com.smartvowificall.ims.policy.ExclusiveRadio;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Root app_process entry point. stdout is a private IPC channel, never a user-facing log. */
public final class RootIdentityMain {
  private static final String CONFIG_DIR = "/data/adb/smartvowificall_ims/config";
  private static final String IMS_DIR = "/data/adb/smartvowificall_ims/ims";
  private static final String RADIO_DIR = "/data/adb/smartvowificall_ims/radio";
  private static final String IMS_PACKAGE = "com.smartvowificall.ims";
  private static final String ENGINE = "/data/adb/modules/smartvowificall/bin/vowifi-engine-arm64";
  private static final int OUTPUT_LIMIT = 262144;
  private RootIdentityMain() {}

  private static volatile Context cachedRootContext;

  public static void main(String[] args) {
    JSONObject output = execute(args);
    int exitCode = output.optBoolean("ok", false) ? 0 : 1;
    System.out.println(output.toString());
    System.out.flush();
    // ActivityThread may create binder or service threads; this is a one-shot helper.
    System.exit(exitCode);
  }

  public static JSONObject execute(String[] args) {
    JSONObject output;
    try {
      if (Process.myUid() != 0)
        throw new Failure("ROOT_REQUIRED");
      String mode = args == null || args.length == 0 ? "snapshot" : args[0];
      if (mode.equals("snapshot") && args.length <= 1)
        output = snapshot(rootContext());
      else if (mode.equals("smsc-read") && args.length == 5) {
        Context context=rootContext();int sub=nonNegativeInt(args[1]),slot=nonNegativeInt(args[2]);
        Identity before=requireCurrentIdentity(context,sub,slot);
        if (!sha256(before.iccid).equals(args[3])) throw new Failure("SUBSCRIPTION_CHANGED");
        String centre = "";
        if ("address".equals(args[4])) {
          Object value = binderCall("isms", "com.android.internal.telephony.ISms",
              "getSmscAddressFromIccEfForSubscriber", new Class<?>[] {int.class, String.class},
              new Object[] {sub, context.getOpPackageName()});
          centre = com.smartvowificall.ims.sms.SmsServiceCentre.normalize(value instanceof String ? (String)value : null);
          if (centre.isEmpty()) throw new Failure("SMS_SMSC_UNAVAILABLE");
        } else if (!"psi".equals(args[4])) throw new Failure("INVALID_ARGUMENT");
        String psi = "23410".equals(before.homePlmn) ? readSmscIdentity(sub) : "";
        if (!before.sameIdentity(requireCurrentIdentity(context,sub,slot))) throw new Failure("SUBSCRIPTION_CHANGED");
        output = new JSONObject().put("ok",true).put("smsc",centre).put("smscPsi",psi);
      }
      else if (mode.equals("install-check") && args.length == 1) {
        JSONObject current = snapshot(rootContext());
        boolean idle = current.optBoolean("callStateKnown", false)
            && !current.optBoolean("callActive", true);
        // Installation sees only this decision, never the private SIM snapshot.
        output = new JSONObject().put("ok", idle).put("code", idle ? "INSTALL_IDLE" : "INSTALL_WAIT_CALL_IDLE");
      }
      else if (mode.equals("radio-check") && args.length == 5) {
        // A dial performs only identity/lease/modem reads. It must not compete with
        // the policy writer's non-blocking IMS transaction lock and fail spuriously.
        output = radioHold(rootContext(), nonNegativeInt(args[1]), nonNegativeInt(args[2]),
            args[3], args[4], true);
      } else if (mode.equals("radio-hold") && args.length == 5) {
        try (ImsLock lock = new ImsLock()) {
          output = radioHold(rootContext(), nonNegativeInt(args[1]), nonNegativeInt(args[2]),
              args[3], args[4], false);
        }
      } else if (mode.equals("radio-release-all") && args.length == 1) {
        try (ImsLock lock = new ImsLock()) {
          Context context = rootContext();
          requireIdle(context);
          boolean released = true;
          for (int slot = 0; slot < 8; slot++) released &= releaseRadio(context, slot);
          output = new JSONObject().put("ok", released).put("released", released)
              .put("code", released ? "RADIO_RELEASED" : "RADIO_RESTORE_PENDING");
        }
      } else if (mode.equals("radio-release") && args.length == 2) {
        try (ImsLock lock = new ImsLock()) {
          Context context = rootContext();
          requireIdle(context);
          boolean released = releaseRadio(context, nonNegativeInt(args[1]));
          output = new JSONObject().put("ok", released).put("released", released)
              .put("code", released ? "RADIO_RELEASED" : "RADIO_RESTORE_PENDING");
        }
      } else if (mode.equals("check-egress") && args.length == 2) {
        if (!validOutputPath(args[1])) throw new Failure("INVALID_OUTPUT_PATH");
        JSONObject config = new JSONObject(new String(Files.readAllBytes(new File(args[1]).toPath()), StandardCharsets.UTF_8));
        String iface = TunEgress.interfaceFromSelector(config.optString("transport", ""));
        requireEgress(iface);
        Context context = rootContext();
        int slot = config.getInt("slot");
        Identity identity = requireCurrentIdentity(context, currentSubForSlot(context, slot), slot);
        if (!identity.iccid.equals(config.optString("iccid"))) throw new Failure("SUBSCRIPTION_CHANGED");
        requireRadioOff(identity);
        output = new JSONObject().put("ok", true).put("code", "EGRESS_CONFIRMED");
      } else if (mode.equals("ims-bind") && (args.length == 5 || args.length == 6)) {
        try (ImsLock lock = new ImsLock()) {
          output = bindIms(rootContext(), nonNegativeInt(args[1]), nonNegativeInt(args[2]),
              args[3], args[4], args.length == 6 ? packageOrEmpty(args[5]) : null);
        }
      } else if (mode.equals("ims-current") && (args.length == 2 || args.length == 3)) {
        Context context = rootContext();
        int slot = nonNegativeInt(args[1]);
        if (slot > 7) throw new Failure("INVALID_SLOT");
        String bound = imsPackage(slot, 1);
        String carrierDefault = args.length == 3 ? packageOrEmpty(args[2])
                                                 : carrierDefaultFor(context, slot, -1, 1);
        output = new JSONObject()
                     .put("ok", true)
                     .put("code", "IMS_CURRENT")
                     .put("package", ImsCarrierOverride.explicitOverride(bound, carrierDefault))
                     .put("carrierDefault", carrierDefault);
      } else if (mode.equals("voice-service-override") && args.length == 6) {
        if (!"true".equals(args[5]) && !"false".equals(args[5]))
          throw new Failure("INVALID_ARGUMENT");
        output = setVoiceServiceOverride(rootContext(), nonNegativeInt(args[1]),
            nonNegativeInt(args[2]), args[3], args[4], "true".equals(args[5]));
      } else if (mode.equals("ims-restore") && args.length == 2) {
        try (ImsLock lock = new ImsLock()) {
          output = restoreIms(rootContext(), nonNegativeInt(args[1]));
        }
      } else if (mode.equals("ims-restore-all") && args.length == 1) {
        try (ImsLock lock = new ImsLock()) {
          Context context = rootContext();
          int slots = telephony(context).getActiveModemCount();
          if (slots < 1 || slots > 8)
            throw new Failure("MODEM_COUNT_UNKNOWN");
          for (int slot = 0; slot < slots; slot++) restoreIms(context, slot);
          output = new JSONObject().put("ok", true).put("code", "IMS_RESTORED");
        }
      } else if (mode.equals("prepare") && args.length == 5) {
        int subId = nonNegativeInt(args[1]);
        int slotId = nonNegativeInt(args[2]);
        if (slotId > 1 || !InterfaceSnapshot.validName(args[3]) || !validOutputPath(args[4]))
          throw new Failure("INVALID_ARGUMENT");
        output = prepare(rootContext(), subId, slotId, args[3], args[4]);
      } else if (mode.equals("compat-check") && args.length == 1) {
        output = compatCheck();
      } else
        throw new Failure("INVALID_ARGUMENT");
    } catch (Throwable error) {
      String code = error instanceof Failure ? ((Failure) error).code
          : error instanceof ExclusiveRadio.ReopenedException ? "RADIO_CONTROL_OVERRIDDEN"
          : "IDENTITY_UNAVAILABLE";
      if (!(error instanceof Failure)) {
        System.err.println("RootIdentityMain error: " + error.getClass().getSimpleName());
      }
      output = new JSONObject();
      try {
        output.put("ok", false).put("code", code).put("callActive", true);
      } catch (Exception ignored) {
      }
    }
    return output;
  }

  /**
   * Must be called on the main Looper thread when running inside a multi-threaded resident daemon
   * (RootDaemonMain), because ActivityThread.systemMain() constructs a Handler on the calling thread.
   */
  static void warmupRootContext() {
    try {
      rootContext();
    } catch (Throwable t) {
      System.err.println("RootIdentityMain warmup failed: " + t.getClass().getSimpleName());
    }
  }

  static synchronized Context rootContext() throws Exception {
    if (cachedRootContext != null) return cachedRootContext;
    if (Looper.myLooper() == null) {
      if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
      else Looper.prepare();
    }
    Class<?> activityThread = Class.forName("android.app.ActivityThread");
    Object thread = activityThread.getMethod("currentActivityThread").invoke(null);
    if (thread == null) thread = activityThread.getMethod("systemMain").invoke(null);
    Context system = (Context) activityThread.getMethod("getSystemContext").invoke(thread);
    // This process really runs as uid 0. Keep its attribution consistent with that identity.
    // The root identity helper likewise uses the actual root caller package.
    cachedRootContext = new ContextWrapper(system) {
      private final AttributionSource attribution = new AttributionSource.Builder(Process.myUid())
                                                        .setPackageName("root")
                                                        .setPid(Process.myPid())
                                                        .build();
      @Override
      public Context getApplicationContext() {
        return this;
      }
      @Override
      public String getPackageName() {
        return "root";
      }
      @Override
      public String getOpPackageName() {
        return "root";
      }
      @Override
      public String getAttributionTag() {
        return null;
      }
      @Override
      public AttributionSource getAttributionSource() {
        return attribution;
      }
    };
    return cachedRootContext;
  }

  private static TelephonyManager telephony(Context context) throws Exception {
    Constructor<TelephonyManager> constructor =
        TelephonyManager.class.getDeclaredConstructor(Context.class);
    constructor.setAccessible(true);
    return constructor.newInstance(context);
  }

  @SuppressWarnings("unchecked")
  private static List<SubscriptionInfo> activeSubscriptions(Context context) throws Exception {
    // Same ISub call as SubscriptionManager, without its failure-to-empty-list conversion or
    // UI visibility filter. Supports API 34-37 ISub signatures.
    List<SubscriptionInfo> active;
    try {
      active = (List<SubscriptionInfo>) binderCall("isub",
          "com.android.internal.telephony.ISub", "getActiveSubscriptionInfoList",
          new Class<?>[] {String.class, String.class, boolean.class},
          new Object[] {"root", null, true});
    } catch (NoSuchMethodException ignored) {
      active = (List<SubscriptionInfo>) binderCall("isub",
          "com.android.internal.telephony.ISub", "getActiveSubscriptionInfoList",
          new Class<?>[] {String.class, String.class},
          new Object[] {"root", null});
    }
    if (active == null)
      throw new Failure("SUBSCRIPTIONS_UNAVAILABLE");
    return active;
  }

  private static Object binderCall(String service, String interfaceName, String methodName,
      Class<?>[] types, Object[] arguments) throws Exception {
    IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                         .getMethod("getService", String.class)
                         .invoke(null, service);
    if (binder == null || !binder.isBinderAlive())
      throw new Failure("SERVICE_UNAVAILABLE");
    Object proxy = Class.forName(interfaceName + "$Stub")
                       .getMethod("asInterface", IBinder.class)
                       .invoke(null, binder);
    if (proxy == null)
      throw new Failure("SERVICE_UNAVAILABLE");
    return Class.forName(interfaceName).getMethod(methodName, types).invoke(proxy, arguments);
  }

  private static int subscriptionCallState(int subId) throws Exception {
    // TelephonyManager otherwise converts a dead Binder/RemoteException to IDLE.
    try {
      return (Integer) binderCall("phone", "com.android.internal.telephony.ITelephony",
          "getCallStateForSubscription", new Class<?>[] {int.class, String.class, String.class},
          new Object[] {subId, "root", null});
    } catch (NoSuchMethodException ignored) {
      return (Integer) binderCall("phone", "com.android.internal.telephony.ITelephony",
          "getCallStateForSubscription", new Class<?>[] {int.class, String.class},
          new Object[] {subId, "root"});
    }
  }

  private static int globalCallState() throws Exception {
    try {
      return (Integer) binderCall("telecom", "com.android.internal.telecom.ITelecomService",
          "getCallStateUsingPackage", new Class<?>[] {String.class, String.class},
          new Object[] {"root", null});
    } catch (NoSuchMethodException ignored) {
      return (Integer) binderCall("telecom", "com.android.internal.telecom.ITelecomService",
          "getCallState", new Class<?>[0], new Object[0]);
    }
  }

  private static String imsPackage(int slot, int feature) throws Exception {
    Object value;
    try {
      value = binderCall("phone", "com.android.internal.telephony.ITelephony",
          "getBoundImsServicePackage", new Class<?>[] {int.class, boolean.class, int.class},
          new Object[] {slot, true, feature});
    } catch (NoSuchMethodException ignored) {
      value = binderCall("phone", "com.android.internal.telephony.ITelephony",
          "getBoundImsServicePackage", new Class<?>[] {int.class, int.class, boolean.class, int.class},
          new Object[] {slot, -10000, true, feature});
    }
    if (!(value instanceof String))
      throw new Failure("IMS_CONFIG_UNKNOWN");
    String result = (String) value;
    if (!result.isEmpty() && !result.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))
      throw new Failure("IMS_CONFIG_UNKNOWN");
    return result;
  }

  /**
   * Carrier-config defaults for the subscription: generic, MMTel-specific and RCS-specific
   * package overrides. Any read failure yields empty defaults, which keeps the strict
   * "any other bound package is a third-party override" behavior.
   */
  private static String[] carrierImsDefaults(Context context, int subId) {
    String generic = "", mmtel = "", rcs = "";
    try {
      CarrierConfigManager manager = context.getSystemService(CarrierConfigManager.class);
      PersistableBundle config = manager == null || subId < 0 ? null : manager.getConfigForSubId(subId);
      if (config != null) {
        generic = trimmed(config.getString(ImsCarrierOverride.KEY_IMS_PACKAGE));
        mmtel = trimmed(config.getString(ImsCarrierOverride.KEY_MMTEL_PACKAGE));
        rcs = trimmed(config.getString(ImsCarrierOverride.KEY_RCS_PACKAGE));
      }
    } catch (Throwable ignored) {
    }
    return new String[] {generic, mmtel, rcs};
  }

  private static String trimmed(String value) {
    return value == null ? "" : value.trim();
  }

  private static String packageOrEmpty(String value) {
    String v = trimmed(value);
    return v.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+") ? v : "";
  }

  /**
   * Carrier-config default IMS package for the slot. The root helper runs as package "root", and
   * the phone process returns an empty carrier config for that caller, so the app process (which
   * holds READ_PHONE_STATE) resolves the default and passes it in; this fallback only covers
   * callers that can read CarrierConfig themselves.
   */
  private static String carrierDefaultFor(Context context, int slot, int subId, int feature)
      throws Exception {
    int sub = subId;
    if (sub < 0) {
      try {
        sub = currentSubForSlot(context, slot);
      } catch (Failure ambiguous) {
        return "";
      }
    }
    if (sub < 0) return "";
    String[] defaults = carrierImsDefaults(context, sub);
    return ImsCarrierOverride.carrierDefault(feature, defaults[0], defaults[1], defaults[2]);
  }

  /** Effective bound package with a pure carrier-config default masked to "" (no override). */
  private static String imsExplicitOverride(Context context, int slot, int subId, int feature,
      String effective, String suppliedDefault) throws Exception {
    if (effective == null || effective.trim().isEmpty()) return "";
    String carrierDefault = suppliedDefault != null
        ? suppliedDefault
        : carrierDefaultFor(context, slot, subId, feature);
    return ImsCarrierOverride.explicitOverride(effective, carrierDefault);
  }

  private static void setMmTel(int slot, String packageName) throws Exception {
    Object accepted;
    try {
      // Android 15-17 (API 35-37) signature with userId (-10000 = USER_CURRENT)
      accepted = binderCall("phone", "com.android.internal.telephony.ITelephony",
          "setBoundImsServiceOverride",
          new Class<?>[] {int.class, int.class, boolean.class, int[].class, String.class},
          new Object[] {slot, -10000, true, new int[] {1}, packageName});
    } catch (NoSuchMethodException ignored) {
      // Android 14 (API 34) signature without userId
      accepted = binderCall("phone", "com.android.internal.telephony.ITelephony",
          "setBoundImsServiceOverride",
          new Class<?>[] {int.class, boolean.class, int[].class, String.class},
          new Object[] {slot, true, new int[] {1}, packageName});
    }
    if (!Boolean.TRUE.equals(accepted))
      throw new Failure("IMS_SET_REJECTED");
    // Queue a getter after the setter on the resolver Handler; this is a configuration barrier,
    // not proof that a MmTelFeature has already connected or registered.
    imsPackage(slot, 1);
  }

  private static int currentSubForSlot(Context context, int slot) throws Exception {
    int result = -1;
    for (SubscriptionInfo info : activeSubscriptions(context))
      if (info.getSimSlotIndex() == slot) {
        if (result != -1)
          throw new Failure("SUBSCRIPTION_AMBIGUOUS");
        result = info.getSubscriptionId();
      }
    return result;
  }

  private static void requireIdle(Context context) throws Exception {
    if (snapshot(context).optBoolean("callActive", true))
      throw new Failure("CALL_ACTIVE_OR_UNKNOWN");
  }

  private static void refreshSlotConfiguration(Context context, int slot, int subId)
      throws Exception {
    // The OEM resolver's test override recalculates all carrier feature entries from EMPTY_MAP.
    // Re-read the *existing* CarrierConfig for this slot. We do not write feature 0/2 override
    // entries, so their original manual-vs-carrier provenance remains in the resolver untouched.
    // app_process's synthetic ActivityThread is not an AMS-registered application thread.
    // The root shell broadcast uses a null caller thread and targets only the phone package.
    run(new ProcessBuilder("/system/bin/am", "broadcast", "--user", "0", "-a",
            "android.telephony.action.CARRIER_CONFIG_CHANGED", "-p", "com.android.phone",
            "--receiver-registered-only", "--receiver-foreground", "--ei",
            "android.telephony.extra.SLOT_INDEX", Integer.toString(slot), "--ei",
            "android.telephony.extra.SUBSCRIPTION_INDEX", Integer.toString(subId)),
        new byte[0], 10000, "IMS_CONFIG_REFRESH_FAILED");
  }

  private static File imsJournal(int slot) throws Exception {
    if (slot < 0 || slot > 7)
      throw new Failure("INVALID_SLOT");
    File dir = new File(IMS_DIR), file = new File(dir, "slot-" + slot + ".json");
    if (!dir.getCanonicalPath().equals(IMS_DIR)
        || !file.getCanonicalPath().equals(file.getAbsolutePath()))
      throw new Failure("INVALID_JOURNAL_PATH");
    return file;
  }

  /** Serializes app recovery, module disable and uninstall across separate app_process calls. */
  private static final class ImsLock implements AutoCloseable {
    final RandomAccessFile file;
    final FileLock lock;
    ImsLock() throws Exception {
      File dir = new File(IMS_DIR), path = new File(dir, ".transaction.lock");
      if (!dir.getCanonicalPath().equals(IMS_DIR)
          || !path.getCanonicalPath().equals(path.getAbsolutePath()))
        throw new Failure("INVALID_JOURNAL_PATH");
      if (!dir.isDirectory() && !dir.mkdirs())
        throw new Failure("JOURNAL_WRITE_FAILED");
      Os.chmod(IMS_DIR, 0700);
      file = new RandomAccessFile(path, "rw");
      FileLock acquired = null;
      try {
        Os.chmod(path.getAbsolutePath(), 0600);
        acquired = file.getChannel().tryLock();
        if (acquired == null)
          throw new Failure("IMS_TRANSACTION_BUSY");
      } catch (Exception e) {
        file.close();
        throw e;
      }
      lock = acquired;
    }
    @Override
    public void close() throws Exception {
      try {
        lock.release();
      } finally {
        file.close();
      }
    }
  }

  private static void verifyFeatures(
      Context context, int slot, int subId, String f0, String f1, String f2) throws Exception {
    // Broadcast delivery and resolver feature queries are asynchronous. Poll the same slot only.
    for (int attempt = 0; attempt < 20; attempt++) {
      if (currentSubForSlot(context, slot) != subId)
        throw new Failure("SUBSCRIPTION_CHANGED");
      if (f0.equals(imsPackage(slot, 0)) && f1.equals(imsPackage(slot, 1))
          && f2.equals(imsPackage(slot, 2)))
        return;
      Thread.sleep(100);
    }
    throw new Failure("IMS_RESTORE_VERIFY_FAILED");
  }

  private static JSONObject bindIms(Context context, int subId, int slot, String key, String home,
      String suppliedDefault) throws Exception {
    if (new File("/data/adb/modules/smartvowificall/disable").exists()
        || new File("/data/adb/modules/smartvowificall/remove").exists()
        || new File("/data/adb/smartvowificall_ims/rollback-pending").exists())
      throw new Failure("MODULE_DISABLED_OR_ROLLBACK");
    File journalFile = imsJournal(slot);
    String f0 = imsPackage(slot, 0), bound = imsPackage(slot, 1), f2 = imsPackage(slot, 2);
    // A package named only by this slot's carrier config (e.g. Google IMS) is a default, not a
    // third-party override: taking MMTel over still restores to that same default.
    String previous = imsExplicitOverride(context, slot, subId, 1, bound, suppliedDefault);
    if (!previous.isEmpty() && !previous.equals(IMS_PACKAGE))
      throw new Failure("OTHER_CARRIER_OVERRIDE_PRESENT");
    requireIdle(context);
    Identity before = requireCurrentIdentity(context, subId, slot);
    if (!sha256(before.iccid).equals(key) || !before.homePlmn.equals(home))
      throw new Failure("SUBSCRIPTION_CHANGED");
    requireRadioOff(before);
    if (!previous.equals(IMS_PACKAGE)) {
      JSONObject journal =
          new JSONObject()
              .put("owner", IMS_PACKAGE)
              .put("slot", slot)
              .put("subId", subId)
              .put("simKey", key)
              .put("homePlmn", home)
              .put("previous1", "")
              .put("feature0", f0)
              .put("feature2", f2)
              .put("provenance", "only-feature1-written;feature0-and-2-manual-map-never-modified");
      writePrivateFile(journalFile, journal.toString().getBytes(StandardCharsets.UTF_8), IMS_DIR);
    } else if (!journalFile.isFile()) {
      throw new Failure("IMS_JOURNAL_MISSING");
    } else {
      // Keep the slot journal aligned after an eSIM profile switch on an already-bound slot.
      JSONObject existing = new JSONObject(
          new String(Files.readAllBytes(journalFile.toPath()), StandardCharsets.UTF_8));
      if (!IMS_PACKAGE.equals(existing.optString("owner")) || existing.optInt("slot", -1) != slot
          || !existing.optString("previous1", "invalid").isEmpty())
        throw new Failure("IMS_JOURNAL_INVALID");
      if (existing.optInt("subId", -2) != subId || !key.equals(existing.optString("simKey"))
          || !home.equals(existing.optString("homePlmn"))) {
        existing.put("subId", subId).put("simKey", key).put("homePlmn", home)
            .put("feature0", f0).put("feature2", f2);
        writePrivateFile(journalFile, existing.toString().getBytes(StandardCharsets.UTF_8), IMS_DIR);
      }
    }
    try {
      setMmTel(slot, IMS_PACKAGE);
      refreshSlotConfiguration(context, slot, subId);
      verifyFeatures(context, slot, subId, f0, IMS_PACKAGE, f2);
      Identity after = requireCurrentIdentity(context, subId, slot);
      if (!before.sameIdentity(after))
        throw new Failure("SUBSCRIPTION_CHANGED");
    } catch (Exception failure) {
      try {
        restoreIms(context, slot);
      } catch (Exception ignored) { /* Journal remains for recovery. */
      }
      throw failure;
    }
    return new JSONObject().put("ok", true).put("code", "IMS_CONFIG_SELECTED");
  }

  private static void applyVoiceServiceOverride(int subId, boolean hasService) throws Exception {
    if (subId < 0) return;
    try {
      binderCall("phone", "com.android.internal.telephony.ITelephony",
          "setVoiceServiceStateOverride",
          new Class<?>[] {int.class, boolean.class, String.class},
          new Object[] {subId, hasService, "root"});
    } catch (NoSuchMethodException ignored) {
      binderCall("phone", "com.android.internal.telephony.ITelephony",
          "setVoiceServiceStateOverride",
          new Class<?>[] {int.class, boolean.class},
          new Object[] {subId, hasService});
    }
  }

  private static JSONObject setVoiceServiceOverride(
      Context context, int subId, int slot, String key, String home, boolean hasService)
      throws Exception {
    if (!hasService) {
      // Clearing is always safe, even when the profile was switched away (eSIM) and the old
      // subscription identity can no longer be read.
      applyVoiceServiceOverride(subId, false);
      return new JSONObject().put("ok", true).put("hasService", false).put("code", "VOICE_OVERRIDE_OFF");
    }
    Identity current = requireCurrentIdentity(context, subId, slot);
    if (!sha256(current.iccid).equals(key) || !current.homePlmn.equals(home))
      throw new Failure("SUBSCRIPTION_CHANGED");
    if (hasService) {
      requireRadioOff(current);
      if (!IMS_PACKAGE.equals(imsPackage(slot, 1)))
        throw new Failure("IMS_NOT_BOUND");
    }
    applyVoiceServiceOverride(subId, hasService);
    return new JSONObject().put("ok", true).put("hasService", hasService)
        .put("code", hasService ? "VOICE_OVERRIDE_ON" : "VOICE_OVERRIDE_OFF");
  }

  private static JSONObject restoreIms(Context context, int slot) throws Exception {
    File journalFile = imsJournal(slot);
    boolean selected = IMS_PACKAGE.equals(imsPackage(slot, 1));
    int currentSub = currentSubForSlot(context, slot);
    if (!selected && !journalFile.isFile()) {
      try { applyVoiceServiceOverride(currentSub, false); } catch (Exception ignored) {}
      return new JSONObject().put("ok", true).put("code", "IMS_ALREADY_RELEASED");
    }
    requireIdle(context);
    int subId = currentSub;
    try { applyVoiceServiceOverride(subId, false); } catch (Exception ignored) {}
    String f0 = imsPackage(slot, 0), f2 = imsPackage(slot, 2);
    String previous = "";
    if (journalFile.isFile()) {
      JSONObject journal = new JSONObject(
          new String(Files.readAllBytes(journalFile.toPath()), StandardCharsets.UTF_8));
      if (!IMS_PACKAGE.equals(journal.optString("owner")) || journal.optInt("slot", -1) != slot
          || !journal.optString("previous1", "invalid").isEmpty())
        throw new Failure("IMS_JOURNAL_INVALID");
      if (journal.optInt("subId", -2) == subId) {
        f0 = journal.getString("feature0");
        f2 = journal.getString("feature2");
      }
    }
    // Do not replay an old subscription's carrier package when a new SIM occupies this slot.
    if (selected)
      setMmTel(slot, previous);
    refreshSlotConfiguration(context, slot, subId);
    for (int attempt = 0; attempt < 20; attempt++) {
      if (currentSubForSlot(context, slot) != subId)
        throw new Failure("SUBSCRIPTION_CHANGED");
      if (f0.equals(imsPackage(slot, 0)) && !IMS_PACKAGE.equals(imsPackage(slot, 1))
          && f2.equals(imsPackage(slot, 2))) {
        Files.deleteIfExists(journalFile.toPath());
        return new JSONObject().put("ok", true).put("code", "IMS_RESTORED");
      }
      Thread.sleep(100);
    }
    throw new Failure("IMS_RESTORE_VERIFY_FAILED");
  }

  private static final class Identity {
    int subId, slotId, simState, rawSimState, phoneId = -1, callState = -1, carrierId = -1;
    String iccid = "", homePlmn = "", label = "";
    String countryIso = "", simOperatorName = "", networkCountryIso = "",
        networkOperatorName = "", networkPlmn = "";
    boolean embedded, opportunistic;
    String iccidSource = "UNAVAILABLE";
    boolean activeRecordIccidAvailable;
    final List<String> identityIssues = new ArrayList<>();
    boolean ready, callStateKnown;
    String identityCode() { return identityIssues.isEmpty() ? "IDENTITY_READY" : identityIssues.get(0); }
    boolean sameIdentity(Identity other) {
      return other != null && subId == other.subId && slotId == other.slotId
          && iccid.equals(other.iccid) && homePlmn.equals(other.homePlmn);
    }
  }

  private static final String RADIO_METHOD_MODEM = "modem";
  private static final String RADIO_METHOD_SUB = "radio_sub";

  private static File radioJournal(int slot) throws Exception {
    if (slot < 0 || slot > 7) throw new Failure("INVALID_SLOT");
    File result = new File(RADIO_DIR, slot + ".json");
    if (!result.getCanonicalPath().equals(result.getAbsolutePath()))
      throw new Failure("RADIO_PATH_INVALID");
    return result;
  }
  private static boolean isModemEnabledForSlot(int phoneId) throws Exception {
    // Per-slot modem stack status (PhoneConfigurationManager / RIL_REQUEST_ENABLE_MODEM).
    // Supports API 34-37 isModemEnabledForSlot signatures.
    Object enabled;
    try {
      enabled = binderCall("phone", "com.android.internal.telephony.ITelephony", "isModemEnabledForSlot",
          new Class<?>[] {int.class, String.class, String.class}, new Object[] {phoneId, "root", null});
    } catch (NoSuchMethodException e1) {
      try {
        enabled = binderCall("phone", "com.android.internal.telephony.ITelephony", "isModemEnabledForSlot",
            new Class<?>[] {int.class, String.class}, new Object[] {phoneId, "root"});
      } catch (NoSuchMethodException e2) {
        enabled = binderCall("phone", "com.android.internal.telephony.ITelephony", "isModemEnabledForSlot",
            new Class<?>[] {int.class}, new Object[] {phoneId});
      }
    }
    if (!(enabled instanceof Boolean)) throw new Failure("RADIO_STATE_UNKNOWN");
    return (Boolean) enabled;
  }
  private static int physicalRadioState(int phoneId) throws Exception {
    // isRadioOn* reads the merged ServiceState in AOSP. Our voice-service
    // override can make that IN_SERVICE while the modem radio remains OFF.
    // getRadioPowerState reads the modem instead and takes a phone index, not subId.
    Object state = binderCall("phone", "com.android.internal.telephony.ITelephony", "getRadioPowerState",
        new Class<?>[] {int.class, String.class, String.class}, new Object[] {phoneId, "root", null});
    if (!(state instanceof Integer)) throw new Failure("RADIO_STATE_UNKNOWN");
    if ((Integer) state == TelephonyManager.RADIO_POWER_OFF) return ExclusiveRadio.OFF;
    if ((Integer) state == TelephonyManager.RADIO_POWER_ON) return ExclusiveRadio.ON;
    // UNAVAILABLE is not evidence of OFF. Do not fall back to service state.
    throw new Failure("RADIO_STATE_UNKNOWN");
  }
  private static String currentLeaseRadioMethod(int slot) {
    try {
      File file = radioJournal(slot);
      if (!file.isFile()) return RADIO_METHOD_MODEM;
      JSONObject lease = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
      String method = lease.optString("method", RADIO_METHOD_MODEM);
      return RADIO_METHOD_SUB.equals(method) ? RADIO_METHOD_SUB : RADIO_METHOD_MODEM;
    } catch (Exception ignored) {
      return RADIO_METHOD_MODEM;
    }
  }
  private static int radioState(Identity identity) throws Exception {
    if (identity.phoneId < 0) throw new Failure("RADIO_STATE_UNKNOWN");
    String method = currentLeaseRadioMethod(identity.slotId);
    if (RADIO_METHOD_SUB.equals(method)) {
      return physicalRadioState(identity.phoneId);
    }
    try {
      return isModemEnabledForSlot(identity.phoneId) ? ExclusiveRadio.ON : ExclusiveRadio.OFF;
    } catch (NoSuchMethodException ignored) {
      return physicalRadioState(identity.phoneId);
    }
  }
  private static boolean tryEnableModemForSlot(int phoneId, boolean on) throws Exception {
    try {
      Object ok = binderCall("phone", "com.android.internal.telephony.ITelephony", "enableModemForSlot",
          new Class<?>[] {int.class, boolean.class}, new Object[] {phoneId, on});
      return Boolean.TRUE.equals(ok);
    } catch (NoSuchMethodException ignored) {
      return false;
    }
  }
  private static boolean trySetSubRadioPower(int subId, int phoneId, boolean on, boolean allowGlobal)
      throws Exception {
    if (subId >= 0) {
      try {
        Object ok = binderCall("phone", "com.android.internal.telephony.ITelephony", "setRadioForSubscriber",
            new Class<?>[] {int.class, boolean.class}, new Object[] {subId, on});
        if (Boolean.TRUE.equals(ok)) return true;
      } catch (NoSuchMethodException ignored) {
      }
    }
    if (phoneId >= 0) {
      try {
        Object ok = binderCall("phone", "com.android.internal.telephony.ITelephony", "setRadioPowerForReason",
            new Class<?>[] {int.class, boolean.class, boolean.class, boolean.class, int.class},
            new Object[] {phoneId, on, false, false, 0});
        // setRadioPowerForReason returns void (null) or boolean depending on AOSP API level.
        if (ok == null || Boolean.TRUE.equals(ok)) return true;
      } catch (NoSuchMethodException ignored) {
      }
    }
    if (allowGlobal) {
      try {
        Object ok = binderCall("phone", "com.android.internal.telephony.ITelephony", "setRadio",
            new Class<?>[] {boolean.class}, new Object[] {on});
        if (Boolean.TRUE.equals(ok)) return true;
      } catch (NoSuchMethodException ignored) {
      }
      try {
        Object ok = binderCall("phone", "com.android.internal.telephony.ITelephony", "setRadioPower",
            new Class<?>[] {boolean.class}, new Object[] {on});
        if (Boolean.TRUE.equals(ok)) return true;
      } catch (NoSuchMethodException ignored) {
      }
    }
    return false;
  }
  /**
   * Per-subscription radio power fallback is safe when there is no other active SIM whose cellular
   * radio could be inadvertently affected (e.g. single-SIM devices, only 1 SIM inserted, or all other
   * active slots are already leased by SmartVoWifiCall).
   */
  private static boolean canUseSubRadioFallback(Context context, int targetSlot) throws Exception {
    List<SubscriptionInfo> active = activeSubscriptions(context);
    if (active.size() <= 1) return true;
    for (SubscriptionInfo info : active) {
      int otherSlot = info.getSimSlotIndex();
      if (otherSlot < 0 || otherSlot == targetSlot) continue;
      if (!radioJournal(otherSlot).isFile()) return false;
    }
    return true;
  }
  private static void updateLeaseRadioMethod(int slot, String method) throws Exception {
    File file = radioJournal(slot);
    if (!file.isFile()) return;
    JSONObject value = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
    if (!method.equals(value.optString("method", RADIO_METHOD_MODEM))) {
      value.put("method", method);
      writePrivateFile(file, value.toString().getBytes(StandardCharsets.UTF_8), RADIO_DIR);
    }
  }
  private static boolean airplaneModeOn() throws Exception {
    // ActivityThread.systemMain() is not an AMS-registered app process, so ContentResolver
    // rejects SettingsProvider queries; read global setting through /system/bin/settings.
    String value = run(new ProcessBuilder("/system/bin/settings", "get", "global", "airplane_mode_on"),
        new byte[0], 5000, "AIRPLANE_STATE_UNKNOWN");
    if ("0".equals(value)) return false;
    if ("1".equals(value)) return true;
    throw new Failure("AIRPLANE_STATE_UNKNOWN");
  }
  private static JSONObject readRadioLease(Identity identity, boolean adopt) throws Exception {
    File file = radioJournal(identity.slotId);
    if (!file.isFile()) return null;
    JSONObject value = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
    if (!IMS_PACKAGE.equals(value.optString("owner")) || value.optInt("slot", -1) != identity.slotId
        || !value.has("restoreOn"))
      throw new Failure("RADIO_LEASE_IDENTITY_CHANGED");
    boolean sameIdentity = value.optInt("subId", -1) == identity.subId
        && sha256(identity.iccid).equals(value.optString("simKey"))
        && identity.homePlmn.equals(value.optString("homePlmn"));
    if (!sameIdentity) {
      if (!adopt) throw new Failure("RADIO_LEASE_IDENTITY_CHANGED");
      // Only radio-hold (under ImsLock) migrates a physical slot lease to the replacement eSIM
      // profile while preserving the original restoreOn intent.
      value.put("subId", identity.subId).put("simKey", sha256(identity.iccid))
          .put("homePlmn", identity.homePlmn).put("offConfirmed", false);
      writePrivateFile(file, value.toString().getBytes(StandardCharsets.UTF_8), RADIO_DIR);
    }
    return value;
  }
  private static void requireRadioOff(Identity identity) throws Exception {
    if (readRadioLease(identity, false) == null || radioState(identity) != ExclusiveRadio.OFF)
      throw new Failure("CELLULAR_RADIO_NOT_OFF");
  }
  private static String radioBootId() throws Exception {
    String value = new String(Files.readAllBytes(new File("/proc/sys/kernel/random/boot_id").toPath()),
        StandardCharsets.US_ASCII).trim();
    if (!value.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"))
      throw new Failure("RADIO_BOOT_ID_UNAVAILABLE");
    return value;
  }
  private static boolean radioOffConfirmed(JSONObject lease) throws Exception {
    // Boot normally restores radio power. Only an ON within the same boot is a conflict.
    return lease != null && lease.optBoolean("offConfirmed", false)
        && radioBootId().equals(lease.optString("offConfirmedBootId"));
  }
  private static ExclusiveRadio.Backend radioBackend(Context context, Identity identity, boolean adopt) {
    return new ExclusiveRadio.Backend() {
      public int state() throws Exception { return radioState(identity); }
      public boolean hasLease() throws Exception { return readRadioLease(identity, adopt) != null; }
      public boolean restoreOn() throws Exception { return readRadioLease(identity, adopt).getBoolean("restoreOn"); }
      public boolean offConfirmed() throws Exception {
        JSONObject lease = readRadioLease(identity, adopt);
        return radioOffConfirmed(lease);
      }
      public void confirmOff() throws Exception {
        JSONObject lease = readRadioLease(identity, false);
        if (lease == null) throw new Failure("RADIO_LEASE_INVALID");
        String bootId = radioBootId();
        if (!lease.optBoolean("offConfirmed", false) || !bootId.equals(lease.optString("offConfirmedBootId"))) {
          lease.put("offConfirmed", true).put("offConfirmedBootId", bootId);
          writePrivateFile(radioJournal(identity.slotId), lease.toString().getBytes(StandardCharsets.UTF_8), RADIO_DIR);
        }
      }
      public void saveLease(boolean restoreOn) throws Exception {
        requireIdle(context);
        JSONObject value = new JSONObject().put("owner", IMS_PACKAGE).put("slot", identity.slotId)
            .put("subId", identity.subId).put("simKey", sha256(identity.iccid))
            .put("homePlmn", identity.homePlmn).put("restoreOn", restoreOn)
            .put("method", RADIO_METHOD_MODEM).put("offConfirmed", false);
        writePrivateFile(radioJournal(identity.slotId), value.toString().getBytes(StandardCharsets.UTF_8), RADIO_DIR);
      }
      public void power(boolean on) throws Exception {
        requireIdle(context);
        // Emergency callback mode can remain active after Telecom becomes idle.
        for (SubscriptionInfo info : activeSubscriptions(context)) {
          Object ecbm = binderCall("phone", "com.android.internal.telephony.ITelephony",
              "getEmergencyCallbackMode", new Class<?>[] {int.class},
              new Object[] {info.getSubscriptionId()});
          if (Boolean.TRUE.equals(ecbm))
            throw new Failure("EMERGENCY_CALLBACK_ACTIVE");
        }
        Identity fresh = requireCurrentIdentity(context, identity.subId, identity.slotId);
        if (!identity.sameIdentity(fresh)) throw new Failure("SUBSCRIPTION_CHANGED");
        String leaseMethod = currentLeaseRadioMethod(identity.slotId);
        if (on && RADIO_METHOD_SUB.equals(leaseMethod)) {
          if (trySetSubRadioPower(identity.subId, identity.phoneId, true, true)) return;
          if (tryEnableModemForSlot(identity.phoneId, true)) return;
          throw new Failure("RADIO_COMMAND_REJECTED");
        }
        // Primary: enableModemForSlot sends ENABLE_MODEM to phoneId only (true per-slot DSDS).
        if (tryEnableModemForSlot(identity.phoneId, on)) {
          updateLeaseRadioMethod(identity.slotId, RADIO_METHOD_MODEM);
          return;
        }
        // Fallback: legacy RILs (e.g. SM8250 on Android 17) or single-SIM setups reject
        // enableModemForSlot(0, false). Safely fall back to per-subscription radio power when no
        // other unleased active SIM could be affected.
        if (on || canUseSubRadioFallback(context, identity.slotId)) {
          boolean singleSim = activeSubscriptions(context).size() <= 1;
          if (trySetSubRadioPower(identity.subId, identity.phoneId, on, singleSim || on)) {
            if (!on) updateLeaseRadioMethod(identity.slotId, RADIO_METHOD_SUB);
            return;
          }
        }
        throw new Failure("RADIO_COMMAND_REJECTED");
      }
      public void forget() throws Exception { Files.deleteIfExists(radioJournal(identity.slotId).toPath()); }
    };
  }
  private static JSONObject radioHold(Context context, int sub, int slot, String key, String home,
      boolean checkOnly) throws Exception {
    try (LpaSlotLock ignored = new LpaSlotLock(slot)) {
      return radioHoldUnlocked(context, sub, slot, key, home, checkOnly);
    }
  }
  private static JSONObject radioHoldUnlocked(Context context, int sub, int slot, String key, String home,
      boolean checkOnly) throws Exception {
    if (!checkOnly && (new File("/data/adb/modules/smartvowificall/disable").exists()
        || new File("/data/adb/modules/smartvowificall/remove").exists()
        || new File("/data/adb/smartvowificall_ims/rollback-pending").exists()))
      throw new Failure("MODULE_DISABLED_OR_ROLLBACK");
    Identity identity = requireCurrentIdentity(context, sub, slot);
    if (!sha256(identity.iccid).equals(key) || !identity.homePlmn.equals(home))
      throw new Failure("SUBSCRIPTION_CHANGED");
    boolean off;
    if (checkOnly) {
      requireRadioOff(identity);
      Identity after = requireCurrentIdentity(context, sub, slot);
      if (!identity.sameIdentity(after)) throw new Failure("SUBSCRIPTION_CHANGED");
      requireRadioOff(after);
      off = true;
    } else off = ExclusiveRadio.hold(radioBackend(context, identity, true));
    return new JSONObject().put("ok", true).put("radioOff", off)
        .put("radioLeaseMethod", currentLeaseRadioMethod(slot))
        .put("code", off ? "CELLULAR_RADIO_OFF" : "RADIO_OFF_PENDING");
  }

  static void requireLpaAccess(Context context, int slot) throws Exception {
    requireIdle(context);
    if (radioJournal(slot).exists() || imsJournal(slot).exists()
        || IMS_PACKAGE.equals(imsPackage(slot, 1)))
      throw new Failure("LPA_PAUSE_VOWIFI_REQUIRED");
    for (SubscriptionInfo info : activeSubscriptions(context)) {
      Object callback = binderCall("phone", "com.android.internal.telephony.ITelephony",
          "getEmergencyCallbackMode", new Class<?>[] {int.class},
          new Object[] {info.getSubscriptionId()});
      if (Boolean.TRUE.equals(callback)) throw new Failure("EMERGENCY_CALLBACK_ACTIVE");
    }
  }
  private static boolean releaseRadio(Context context, int slot) throws Exception {
    File file = radioJournal(slot);
    if (!file.isFile()) return true;
    JSONObject lease = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
    if (!IMS_PACKAGE.equals(lease.optString("owner")) || lease.optInt("slot", -1) != slot)
      throw new Failure("RADIO_LEASE_INVALID");
    String leaseMethod = lease.optString("method", RADIO_METHOD_MODEM);
    // Do not apply an old SIM's radio preference to a replacement card.
    int sub = currentSubForSlot(context, slot);
    if (sub != lease.optInt("subId", -1)) {
      // eSIM profile switch or eSIM disabled (sub < 0): the leased profile is gone. Restore the
      // physical slot's modem by phoneId without requiring the vanished profile's identity.
      if (IMS_PACKAGE.equals(imsPackage(slot, 1))) throw new Failure("RADIO_WAIT_IMS_STOP");
      if (lease.optBoolean("restoreOn", false)) {
        if (airplaneModeOn()) return false;
        requireIdle(context);
        int phoneId = sub >= 0 ? subscriptionMapping("getPhoneId", sub) : slot;
        if (phoneId < 0) phoneId = slot;
        boolean restored = RADIO_METHOD_SUB.equals(leaseMethod)
            ? (trySetSubRadioPower(sub, phoneId, true, true) || tryEnableModemForSlot(phoneId, true))
            : (tryEnableModemForSlot(phoneId, true) || trySetSubRadioPower(sub, phoneId, true, true));
        if (!restored) throw new Failure("RADIO_COMMAND_REJECTED");
      }
      Files.deleteIfExists(file.toPath());
      return true;
    }
    Identity identity = requireCurrentIdentity(context, sub, slot);
    readRadioLease(identity, false);
    if (IMS_PACKAGE.equals(imsPackage(slot, 1))
        || new File("/data/adb/smartvowificall_ims/run/" + identity.iccid + ".pid").exists())
      throw new Failure("RADIO_WAIT_IMS_STOP");
    return ExclusiveRadio.release(radioBackend(context, identity, false), airplaneModeOn());
  }

  private static int subscriptionMapping(String method, int subId) throws Exception {
    return (Integer) binderCall("isub", "com.android.internal.telephony.ISub", method,
        new Class<?>[] {int.class}, new Object[] {subId});
  }

  // Same subscription-specific ISIM / USIM order as Android SmsManager.getSmscIdentity().
  // The optional EF is not available on every Android release or subscription.
  private static String readSmscIdentity(int subId) throws Failure {
    for (int appType : new int[] {TelephonyManager.APPTYPE_ISIM, TelephonyManager.APPTYPE_USIM}) {
      Object uri;
      try {
        uri = binderCall("iphonesubinfo", "com.android.internal.telephony.IPhoneSubInfo",
            "getSmscIdentity", new Class<?>[] {int.class, int.class}, new Object[] {subId, appType});
      } catch (NoSuchMethodException unavailable) {
        return "";
      } catch (Exception unavailable) {
        continue;
      }
      if (!(uri instanceof android.net.Uri)) continue;
      String value = uri.toString();
      if (value.isEmpty()) continue;
      if (value.length() > 255 || !value.matches("[!-~]+")) throw new Failure("SMS_PSI_INVALID");
      return value;
    }
    return "";
  }

  private static String currentIccid(int subId) throws Exception {
    Object value;
    try {
      value = binderCall("iphonesubinfo", "com.android.internal.telephony.IPhoneSubInfo",
          "getIccSerialNumberForSubscriber", new Class<?>[] {int.class, String.class, String.class},
          new Object[] {subId, "root", null});
    } catch (NoSuchMethodException ignored) {
      value = binderCall("iphonesubinfo", "com.android.internal.telephony.IPhoneSubInfo",
          "getIccSerialNumberForSubscriber", new Class<?>[] {int.class, String.class},
          new Object[] {subId, "root"});
    }
    return value instanceof String ? normalizeIccid((String) value) : "";
  }

  private static int currentRawSimState(int phoneId) throws Exception {
    return (Integer) binderCall("phone", "com.android.internal.telephony.ITelephony",
        "getSimStateForSlotIndex", new Class<?>[] {int.class}, new Object[] {phoneId});
  }

  private static boolean mainlandHome(String homePlmn) {
    return PolicyEngine.validHomePlmn(homePlmn)
        && (homePlmn.startsWith("460") || homePlmn.startsWith("461"));
  }

  private static String currentMainlandRecordIccid(Context context, Identity expected) throws Exception {
    // This is a fresh ISub record, not EF_ICCID. Permit it only for excluded mainland SIMs;
    // foreign SIM provisioning and takeover still require the direct PhoneSubInfo identity.
    if (!mainlandHome(expected.homePlmn)) return "";
    SubscriptionInfo found = null;
    for (SubscriptionInfo current : activeSubscriptions(context)) {
      if (current.getSubscriptionId() != expected.subId) continue;
      if (found != null || current.getSimSlotIndex() != expected.slotId) throw new Failure("SUBSCRIPTION_CHANGED");
      found = current;
    }
    if (found == null) throw new Failure("SUBSCRIPTION_CHANGED");
    String operator = emptyIfNull(found.getMccString()) + emptyIfNull(found.getMncString());
    if (!expected.homePlmn.equals(operator)) throw new Failure("SUBSCRIPTION_CHANGED");
    return normalizeIccid(found.getIccId());
  }

  private static String perPhoneProp(String key, int phoneId) {
    try {
      String values = (String) Class.forName("android.os.SystemProperties")
                          .getMethod("get", String.class, String.class)
                          .invoke(null, key, "");
      if (values == null || values.isEmpty()) return "";
      String[] perPhone = values.split(",", -1);
      return phoneId >= 0 && phoneId < perPhone.length ? perPhone[phoneId].trim() : "";
    } catch (Exception ignored) {
      return "";
    }
  }

  private static String currentHomePlmn(int phoneId) throws Exception {
    // This is the live SIM/HPLMN property read by AOSP getSimOperatorNumericForPhone. Do not use
    // gsm.operator.numeric (visited network) or a previously saved SubscriptionInfo/ICCID value.
    String values = (String) Class.forName("android.os.SystemProperties")
                        .getMethod("get", String.class, String.class)
                        .invoke(null, "gsm.sim.operator.numeric", "");
    String[] perPhone = values.split(",", -1);
    return phoneId >= 0 && phoneId < perPhone.length ? perPhone[phoneId] : "";
  }

  private static String readFailureCode(String field, Throwable error) {
    while (error instanceof InvocationTargetException && error.getCause() != null) error = error.getCause();
    if (error instanceof SecurityException) return field + "_DENIED";
    if (error instanceof NoSuchMethodException || error instanceof ClassNotFoundException)
      return field + "_API_UNAVAILABLE";
    if (error instanceof android.os.RemoteException) return field + "_REMOTE_FAILURE";
    if (error instanceof Failure && ((Failure) error).code.equals("SERVICE_UNAVAILABLE"))
      return field + "_SERVICE_UNAVAILABLE";
    return field + "_READ_FAILED";
  }

  private static Identity readIdentity(Context context, SubscriptionInfo info) throws Exception {
    Identity row = new Identity();
    row.subId = info.getSubscriptionId();
    row.slotId = info.getSimSlotIndex();
    row.carrierId = info.getCarrierId();
    CharSequence label = info.getCarrierName();
    row.label = label == null ? "" : label.toString();
    row.countryIso = emptyIfNull(info.getCountryIso());
    try { row.embedded = info.isEmbedded(); } catch (Throwable ignored) {}
    try { row.opportunistic = info.isOpportunistic(); } catch (Throwable ignored) {}
    try {
      row.phoneId = subscriptionMapping("getPhoneId", row.subId);
      int currentSlot = subscriptionMapping("getSlotIndex", row.subId);
      if (row.phoneId < 0 || currentSlot != row.slotId) row.identityIssues.add("SUBSCRIPTION_MAPPING_CHANGED");
    } catch (Exception error) {
      row.identityIssues.add(readFailureCode("SUBSCRIPTION_MAPPING", error));
    }
    if (row.phoneId >= 0) {
      if (row.countryIso.isEmpty()) row.countryIso = perPhoneProp("gsm.sim.operator.iso-country", row.phoneId);
      row.simOperatorName = perPhoneProp("gsm.sim.operator.alpha", row.phoneId);
      row.networkCountryIso = perPhoneProp("gsm.operator.iso-country", row.phoneId);
      row.networkOperatorName = perPhoneProp("gsm.operator.alpha", row.phoneId);
      row.networkPlmn = perPhoneProp("gsm.operator.numeric", row.phoneId);
    }
    try {
      if (row.phoneId >= 0) {
        row.rawSimState = currentRawSimState(row.phoneId);
        // ITelephony returns the internal LOADED state (10); public SIM_STATE_READY is 5.
        row.simState = row.rawSimState == 10 ? TelephonyManager.SIM_STATE_READY : row.rawSimState;
      }
      if (row.simState != TelephonyManager.SIM_STATE_READY) row.identityIssues.add("SIM_NOT_READY");
    } catch (Exception error) {
      row.identityIssues.add(readFailureCode("SIM_STATE", error));
    }
    try {
      row.homePlmn = currentHomePlmn(row.phoneId);
      if (!PolicyEngine.validHomePlmn(row.homePlmn)) row.identityIssues.add("HOME_PLMN_UNAVAILABLE");
      String mcc = emptyIfNull(info.getMccString()), mnc = emptyIfNull(info.getMncString());
      // Fresh ISub metadata is a consistency check, never a fallback source of identity.
      if (!mcc.isEmpty() && !mnc.isEmpty() && !(mcc + mnc).equals(row.homePlmn))
        row.identityIssues.add("HOME_PLMN_SUBSCRIPTION_MISMATCH");
    } catch (Exception error) {
      row.identityIssues.add(readFailureCode("HOME_PLMN", error));
    }
    try {
      String recordIccid = normalizeIccid(info.getIccId());
      row.activeRecordIccidAvailable = !recordIccid.isEmpty();
      row.iccid = currentIccid(row.subId);
      if (!row.iccid.isEmpty()) row.iccidSource = "PHONE_SUB_INFO";
      if (row.iccid.isEmpty() && mainlandHome(row.homePlmn) && !recordIccid.isEmpty()) {
        String currentRecord = currentMainlandRecordIccid(context, row);
        if (recordIccid.equals(currentRecord)) {
          row.iccid = currentRecord;
          row.iccidSource = "ACTIVE_SUBSCRIPTION_RECORD";
        } else row.identityIssues.add("ICCID_SUBSCRIPTION_MISMATCH");
      }
      if (row.iccid.isEmpty()) row.identityIssues.add("ICCID_UNAVAILABLE");
      if (!recordIccid.isEmpty() && !recordIccid.equals(row.iccid)) row.identityIssues.add("ICCID_SUBSCRIPTION_MISMATCH");
    } catch (Exception error) {
      row.identityIssues.add(readFailureCode("ICCID", error));
    }
    try {
      String serialAgain = currentIccid(row.subId);
      boolean serialMatches = serialAgain.equals(row.iccid);
      if (!serialMatches && serialAgain.isEmpty() && row.iccidSource.equals("ACTIVE_SUBSCRIPTION_RECORD"))
        serialMatches = row.iccid.equals(currentMainlandRecordIccid(context, row));
      int stateAgain = row.phoneId < 0 ? 0 : currentRawSimState(row.phoneId);
      if (subscriptionMapping("getPhoneId", row.subId) != row.phoneId
          || subscriptionMapping("getSlotIndex", row.subId) != row.slotId
          || !serialMatches || !currentHomePlmn(row.phoneId).equals(row.homePlmn)
          || (stateAgain != TelephonyManager.SIM_STATE_READY && stateAgain != 10))
        row.identityIssues.add("SUBSCRIPTION_CHANGED_DURING_READ");
    } catch (Exception error) {
      row.identityIssues.add(readFailureCode("IDENTITY_RECHECK", error));
    }
    // An empty/redacted/changed identity is never replaced with an old saved ICCID.
    row.ready = row.identityIssues.isEmpty() && row.simState == TelephonyManager.SIM_STATE_READY
        && !row.iccid.isEmpty() && PolicyEngine.validHomePlmn(row.homePlmn);
    try {
      row.callState = subscriptionCallState(row.subId);
      row.callStateKnown = row.callState == TelephonyManager.CALL_STATE_IDLE
          || row.callState == TelephonyManager.CALL_STATE_RINGING
          || row.callState == TelephonyManager.CALL_STATE_OFFHOOK;
    } catch (Exception ignored) {
      row.callState = -1;
    }
    return row;
  }

  private static JSONObject snapshot(Context context) throws Exception {
    JSONArray sims = new JSONArray();
    boolean callActive = false, callKnown = true;
    for (SubscriptionInfo info : activeSubscriptions(context)) {
      Identity row = readIdentity(context, info);
      JSONObject sim = new JSONObject()
                           .put("subId", row.subId)
                           .put("slotId", row.slotId)
                           .put("iccid", row.iccid)
                            .put("iccidSource", row.iccidSource)
                            .put("activeRecordIccidAvailable", row.activeRecordIccidAvailable)
                           .put("simKey", row.iccid.isEmpty() ? "" : sha256(row.iccid))
                           .put("homePlmn", row.homePlmn)
                           .put("ready", row.ready)
                           .put("simState", row.simState)
                            .put("rawSimState", row.rawSimState)
                            .put("phoneId", row.phoneId)
                            .put("carrierId", row.carrierId)
                            .put("countryIso", row.countryIso)
                            .put("carrierName", row.label)
                            .put("simOperatorName", row.simOperatorName)
                            .put("networkCountryIso", row.networkCountryIso)
                            .put("networkOperatorName", row.networkOperatorName)
                            .put("networkPlmn", row.networkPlmn)
                            .put("isEmbedded", row.embedded)
                            .put("isOpportunistic", row.opportunistic)
                            .put("identityCode", row.identityCode())
                            .put("identityIssues", new JSONArray(row.identityIssues))
                           .put("callState", row.callState)
                           .put("callStateKnown", row.callStateKnown)
                           .put("label", row.label);
      sims.put(sim);
      callKnown &= row.callStateKnown;
      callActive |= !row.callStateKnown || row.callState != TelephonyManager.CALL_STATE_IDLE;
    }
    // Also cover non-subscription Telecom calls; no actual call is placed or answered.
    try {
      int global = globalCallState();
      boolean known = global >= TelephonyManager.CALL_STATE_IDLE
          && global <= TelephonyManager.CALL_STATE_OFFHOOK;
      callKnown &= known;
      callActive |= !known || global != TelephonyManager.CALL_STATE_IDLE;
    } catch (Exception ignored) {
      callKnown = false;
      callActive = true;
    }
    JSONArray heldRadioSlots = new JSONArray();
    for (int slot = 0; slot < 8; slot++) {
      try {
        if (radioJournal(slot).isFile()) heldRadioSlots.put(slot);
      } catch (Exception ignored) {
      }
    }
    return new JSONObject()
        .put("ok", true)
        .put("code", "SNAPSHOT")
        .put("sims", sims)
        .put("heldRadioSlots", heldRadioSlots)
        .put("callStateKnown", callKnown)
        .put("callActive", callActive);
  }

  private static Identity requireCurrentIdentity(Context context, int subId, int slotId)
      throws Exception {
    Identity found = null;
    for (SubscriptionInfo info : activeSubscriptions(context)) {
      if (info.getSubscriptionId() != subId)
        continue;
      if (found != null || info.getSimSlotIndex() != slotId)
        throw new Failure("SUBSCRIPTION_CHANGED");
      found = readIdentity(context, info);
    }
    if (found == null)
      throw new Failure("SUBSCRIPTION_CHANGED");
    if (!found.ready)
      throw new Failure(found.identityCode());
    return found;
  }

  private static JSONObject prepare(
      Context context, int subId, int slotId, String iface, String outputPath) throws Exception {
    requireEgress(iface);
    Identity before = requireCurrentIdentity(context, subId, slotId);
    requireRadioOff(before);
    if (!before.callStateKnown || before.callState != TelephonyManager.CALL_STATE_IDLE)
      throw new Failure("CALL_ACTIVE_OR_UNKNOWN");
    String dnsTarget = ClashConfig.isBuiltinTun(iface) ? ClashConfig.ENGINE_DNS_TARGET : "";
    JSONObject template = new JSONObject()
                              .put("enabled", true)
                              .put("transport", TunEgress.selector(iface))
                              .put("slot", slotId)
                              .put("iccid", before.iccid)
                              .put("mcc", before.homePlmn.substring(0, 3))
                               .put("mnc", before.homePlmn.substring(3))
                               .put("mncLen", before.homePlmn.length() - 3)
                               .put("imsRealm", homeImsRealm(before.homePlmn))
                               .put("epdgFqdn", "")
                               .put("dns", dnsTarget)
                               .put("smsc", "");
    // No old profile, phone number, SMSC or cached IMS identity enters this candidate.
    if (before.carrierId > 0) template.put("carrierId", before.carrierId);
    SimCredentials credentials;
    try {
      credentials = SimCredentials.read((method, id, attributed) -> binderCall("iphonesubinfo",
          "com.android.internal.telephony.IPhoneSubInfo", method,
          attributed ? new Class<?>[] {int.class, String.class, String.class} : new Class<?>[] {int.class},
          attributed ? new Object[] {id, "root", null} : new Object[] {id}), subId, before.phoneId);
    } catch (SimCredentials.ReadFailure e) {
      throw new Failure(e.code);
    }
    for (Map.Entry<String, String> field : credentials.fields().entrySet())
      template.put(field.getKey(), field.getValue());
    validateConfig(template, before, iface);
    writeValidatedConfig(context, before, outputPath, template);
    return new JSONObject().put("ok", true).put("code", "PREPARED");
  }

  private static void validateConfig(JSONObject config, Identity current, String iface)
      throws Exception {
    String expectedDns = ClashConfig.isBuiltinTun(iface) ? ClashConfig.ENGINE_DNS_TARGET : "";
    if (!validPreparedIdentity(current.iccid, current.homePlmn, current.slotId,
            config.optString("iccid", ""), config.optString("mcc", ""), config.optString("mnc", ""),
            config.optInt("slot", -1), config.optString("imsi", ""), config.optString("imei", ""))
        || !config.optBoolean("enabled", false)
        || !TunEgress.selector(iface).equals(config.optString("transport", ""))
        || config.optInt("mncLen", -1) != current.homePlmn.length() - 3
        || !homeImsRealm(current.homePlmn).equals(config.optString("imsRealm", ""))
        || !config.has("epdgFqdn") || !config.optString("epdgFqdn").isEmpty()
        || !config.has("dns") || !expectedDns.equals(config.optString("dns"))
        || !config.has("smsc") || !config.optString("smsc").isEmpty()
        || (current.carrierId > 0 && config.optInt("carrierId", -1) != current.carrierId))
      throw new Failure("CONFIG_IDENTITY_MISMATCH");
  }

  static String homeImsRealm(String homePlmn) {
    if (!PolicyEngine.validHomePlmn(homePlmn)) throw new IllegalArgumentException("INVALID_HOME_PLMN");
    String mnc = homePlmn.substring(3);
    return "ims.mnc" + (mnc.length() == 2 ? "0" + mnc : mnc)
        + ".mcc" + homePlmn.substring(0, 3) + ".3gppnetwork.org";
  }

  private static void requireEgress(String iface) throws Failure {
    try {
      int clashId = ClashConfig.instanceForTun(iface);
      if (clashId >= 0) {
        ClashConfig.InstanceSpec spec = ClashConfig.spec(clashId);
        File owner = new File(spec.netnsOwnerPath);
        if (!owner.isFile() || Files.isSymbolicLink(owner.toPath()))
          throw new Failure("TUN_REQUIRED_OR_UNAVAILABLE");
        String[] parts = new String(Files.readAllBytes(owner.toPath()), StandardCharsets.US_ASCII)
            .trim().split("\\s+");
        if (parts.length != 3 || !asciiDigits(parts[0], 1, 10) || !asciiDigits(parts[1], 1, 20)
            || parts[2].isEmpty())
          throw new Failure("TUN_REQUIRED_OR_UNAVAILABLE");
        String netnsProc = "/proc/" + parts[0] + "/ns/net";
        String liveNs = Os.readlink(netnsProc);
        String rootNs = Os.readlink("/proc/1/ns/net");
        if (!parts[2].equals(liveNs) || liveNs.equals(rootNs))
          throw new Failure("TUN_REQUIRED_OR_UNAVAILABLE");
        String dev = spec.tunDevice;
        String flags = run(new ProcessBuilder("/system/bin/nsenter", "--net=" + netnsProc,
            "--", "/system/bin/unshare", "-m", "--", "/system/bin/sh", "-c",
            "mount -o private none / && mount -o private none /sys && mount -t sysfs sysfs /sys "
                + "&& ip -4 addr show dev " + dev + " | grep -q '" + spec.tunIpv4 + "' "
                + "&& ip -4 route show default dev " + dev + " | grep -q 'default' "
                + "&& cat /sys/class/net/" + dev + "/tun_flags"),
            new byte[0], 5000, "TUN_REQUIRED_OR_UNAVAILABLE");
        if (!TunEgress.isTunFlags(flags)) throw new Failure("TUN_REQUIRED_OR_UNAVAILABLE");
        return;
      }
      TunEgress.requireInterface(iface);
    } catch (Failure f) {
      throw f;
    } catch (Exception error) {
      throw new Failure("EGRESS_UNAVAILABLE");
    }
  }

  private static void writeValidatedConfig(Context context, Identity expected, String outputPath,
      JSONObject config) throws Exception {
    if (!validOutputPath(outputPath)) throw new Failure("INVALID_OUTPUT_PATH");
    File dir = new File(CONFIG_DIR), destination = new File(outputPath);
    if (!dir.getCanonicalPath().equals(CONFIG_DIR)
        || !destination.getCanonicalPath().equals(outputPath)) throw new Failure("INVALID_OUTPUT_PATH");
    if (!dir.isDirectory() && !dir.mkdirs()) throw new Failure("CONFIG_WRITE_FAILED");
    Os.chmod(CONFIG_DIR, 0700);
    if (Files.isSymbolicLink(destination.toPath()) || destination.isDirectory())
      throw new Failure("INVALID_OUTPUT_PATH");
    if (!new File(ENGINE).canExecute()) throw new Failure("ENGINE_VALIDATOR_UNAVAILABLE");
    File candidate = File.createTempFile(".candidate-", ".json", dir);
    byte[] bytes = config.toString().getBytes(StandardCharsets.UTF_8);
    try {
      Os.chmod(candidate.getAbsolutePath(), 0600);
      try (FileOutputStream stream = new FileOutputStream(candidate)) {
        stream.write(bytes);
        stream.getFD().sync();
      }
      // This is a runtime configuration. The stock create-template validator intentionally
      // accepts only wifi, while runtime ParseJSON/Validate supports explicit interfaces.
      // Strict verify also compares the candidate identity against the live SIM.
      String result = run(new ProcessBuilder(ENGINE, "config-verify", "--strict", candidate.getAbsolutePath()),
          new byte[0], 10000, "ENGINE_VALIDATION_FAILED");
      JSONObject validation;
      try { validation = new JSONObject(result); }
      catch (Exception e) { throw new Failure("ENGINE_VALIDATOR_OUTPUT_INVALID"); }
      if (!validation.optBoolean("ok", false)) throw new Failure("CANDIDATE_INVALID");
      // Schema validation may take time. Recheck the live identity and call state immediately
      // before committing this exact validated candidate; the existing config survives failures.
      Identity current = requireCurrentIdentity(context, expected.subId, expected.slotId);
      if (!expected.sameIdentity(current) || expected.carrierId != current.carrierId)
        throw new Failure("SUBSCRIPTION_CHANGED");
      if (!current.callStateKnown || current.callState != TelephonyManager.CALL_STATE_IDLE)
        throw new Failure("CALL_ACTIVE_OR_UNKNOWN");
      requireEgress(TunEgress.interfaceFromSelector(config.optString("transport", "")));
      requireRadioOff(current);
      Os.rename(candidate.getAbsolutePath(), destination.getAbsolutePath());
    } finally {
      Arrays.fill(bytes, (byte) 0);
      Files.deleteIfExists(candidate.toPath());
    }
  }

  static boolean validPreparedIdentity(String iccid, String homePlmn, int slot, String resultIccid,
      String resultMcc, String resultMnc, int resultSlot, String imsi, String imei) {
    return !normalizeIccid(iccid).isEmpty() && PolicyEngine.validHomePlmn(homePlmn)
        && iccid.equals(normalizeIccid(resultIccid)) && slot == resultSlot
        && homePlmn.substring(0, 3).equals(resultMcc) && homePlmn.substring(3).equals(resultMnc)
        && asciiDigits(imsi, 15, 15) && imsi.startsWith(homePlmn) && asciiDigits(imei, 15, 15);
  }

  /** Fixed subprocess arguments; stderr is drained without logging or mixing into private JSON. */
  private static String run(
      ProcessBuilder builder, byte[] input, long timeoutMs, String failureCode) throws Exception {
    java.lang.Process child = builder.start();
    Collector stdout = new Collector(child.getInputStream(), true);
    Collector stderr = new Collector(child.getErrorStream(), false);
    Thread outThread = new Thread(stdout, "identity-stdout");
    Thread errThread = new Thread(stderr, "identity-stderr");
    outThread.setDaemon(true);
    errThread.setDaemon(true);
    outThread.start();
    errThread.start();
    try {
      try {
        child.getOutputStream().write(input);
      } finally {
        child.getOutputStream().close();
        Arrays.fill(input, (byte) 0);
      }
      if (!child.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
        child.destroyForcibly();
        throw new Failure(failureCode);
      }
      outThread.join(1000);
      errThread.join(1000);
      if (outThread.isAlive() || stdout.failed || stdout.overflow)
        throw new Failure(failureCode);
      String result = stdout.bytes.toString(StandardCharsets.UTF_8.name()).trim();
      if (child.exitValue() != 0) {
        String code = failureCode;
        try {
          JSONObject error = new JSONObject(result);
          String candidateCode = error.optString("code", "");
          if (!error.optBoolean("ok", true) && candidateCode.matches("[A-Z0-9_]{3,80}")) code = candidateCode;
        } catch (Exception ignored) { }
        throw new Failure(code);
      }
      return result;
    } finally {
      child.destroy();
      try {
        child.getInputStream().close();
        child.getErrorStream().close();
      } catch (Exception ignored) {
      }
    }
  }

  private static final class Collector implements Runnable {
    final InputStream stream;
    final boolean retain;
    final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    volatile boolean failed, overflow;
    Collector(InputStream stream, boolean retain) {
      this.stream = stream;
      this.retain = retain;
    }
    @Override
    public void run() {
      byte[] buffer = new byte[4096];
      try (InputStream in = stream) {
        int n;
        while ((n = in.read(buffer)) != -1)
          if (retain) {
            if (bytes.size() + n <= OUTPUT_LIMIT)
              bytes.write(buffer, 0, n);
            else
              overflow = true;
          }
      } catch (Exception ignored) {
        failed = true;
      } finally {
        Arrays.fill(buffer, (byte) 0);
      }
    }
  }

  static boolean validOutputPath(String path) {
    if (path == null || !path.startsWith(CONFIG_DIR + "/") || !path.endsWith(".json"))
      return false;
    return asciiDigits(path.substring(CONFIG_DIR.length() + 1, path.length() - 5), 1, 32);
  }

  private static void writePrivateFile(File destination, byte[] bytes, String directory)
      throws Exception {
    File dir = new File(directory);
    if (!dir.getCanonicalPath().equals(directory)
        || !destination.getCanonicalPath().equals(destination.getAbsolutePath()))
      throw new Failure("INVALID_OUTPUT_PATH");
    if (!dir.isDirectory() && !dir.mkdirs())
      throw new Failure("CONFIG_WRITE_FAILED");
    Os.chmod(directory, 0700);
    if (Files.isSymbolicLink(destination.toPath()) || destination.isDirectory())
      throw new Failure("INVALID_OUTPUT_PATH");
    File temporary = File.createTempFile(".identity-", ".tmp", dir);
    try {
      Os.chmod(temporary.getAbsolutePath(), 0600);
      try (FileOutputStream stream = new FileOutputStream(temporary)) {
        stream.write(bytes);
        stream.getFD().sync();
      }
      Os.rename(temporary.getAbsolutePath(), destination.getAbsolutePath());
      Os.chmod(destination.getAbsolutePath(), 0600);
    } finally {
      Arrays.fill(bytes, (byte) 0);
      Files.deleteIfExists(temporary.toPath());
    }
  }

  static String normalizeIccid(String value) {
    if (value == null)
      return "";
    int end = value.length();
    while (end > 0 && (value.charAt(end - 1) == 'F' || value.charAt(end - 1) == 'f')) end--;
    String normalized = value.substring(0, end);
    return asciiDigits(normalized, 18, 22) ? normalized : "";
  }
  static boolean asciiDigits(String value, int min, int max) {
    if (value == null || value.length() < min || value.length() > max)
      return false;
    for (int i = 0; i < value.length(); i++)
      if (value.charAt(i) < '0' || value.charAt(i) > '9')
        return false;
    return true;
  }
  private static int nonNegativeInt(String value) throws Failure {
    if (!asciiDigits(value, 1, 10))
      throw new Failure("INVALID_ARGUMENT");
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException e) {
      throw new Failure("INVALID_ARGUMENT");
    }
  }
  private static String emptyIfNull(String value) {
    return value == null ? "" : value;
  }
  private static String sha256(String value) throws Exception {
    byte[] digest =
        MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
    StringBuilder out = new StringBuilder();
    for (byte b : digest) out.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
    return out.toString();
  }
  private static JSONObject compatCheck() throws Exception {
    int api = android.os.Build.VERSION.SDK_INT;
    boolean moduleInstalled = new File("/data/adb/modules/smartvowificall/module.prop").isFile()
        && !new File("/data/adb/modules/smartvowificall/disable").exists();
    boolean engineBinaryReady = new File(ENGINE).canExecute();

    String imsVariant = "";
    String modemVariant = "";
    String voiceVariant = "";
    boolean iccAuthAvailable = false;
    boolean radioPowerStateMethodPresent = false;
    try {
      Class<?> tel = Class.forName("com.android.internal.telephony.ITelephony");
      radioPowerStateMethodPresent = hasMethod(tel, "getRadioPowerState",
          int.class, String.class, String.class);
      if (hasMethod(tel, "setBoundImsServiceOverride", int.class, int.class, boolean.class, int[].class, String.class)) {
        imsVariant = "api35_5arg";
      } else if (hasMethod(tel, "setBoundImsServiceOverride", int.class, boolean.class, int[].class, String.class)) {
        imsVariant = "api34_4arg";
      }
      if (hasMethod(tel, "enableModemForSlot", int.class, boolean.class)) {
        if (hasMethod(tel, "isModemEnabledForSlot", int.class, String.class, String.class)) {
          modemVariant = "api35_3arg";
        } else if (hasMethod(tel, "isModemEnabledForSlot", int.class, String.class)) {
          modemVariant = "api34_2arg";
        } else if (hasMethod(tel, "isModemEnabledForSlot", int.class)) {
          modemVariant = "api34_1arg";
        }
      }
      if (hasMethod(tel, "setVoiceServiceStateOverride", int.class, boolean.class, String.class)) {
        voiceVariant = "api35_3arg";
      } else if (hasMethod(tel, "setVoiceServiceStateOverride", int.class, boolean.class)) {
        voiceVariant = "api34_2arg";
      }
      iccAuthAvailable =
          hasMethod(tel, "getIccAuthentication", int.class, String.class, String.class, int.class, int.class, String.class)
          || hasMethod(tel, "getIccAuthentication", int.class, String.class, int.class, int.class, String.class);
    } catch (Throwable ignored) {}
    if (!iccAuthAvailable) {
      try {
        Class<?> subInfo = Class.forName("com.android.internal.telephony.IPhoneSubInfo");
        iccAuthAvailable =
            hasMethod(subInfo, "getIccAuthentication", int.class, String.class, String.class, int.class, int.class, String.class)
            || hasMethod(subInfo, "getIccAuthentication", int.class, String.class, int.class, int.class, String.class);
      } catch (Throwable ignored) {}
    }

    com.smartvowificall.ims.policy.ChipsetStrategy.Family family =
        com.smartvowificall.ims.policy.ChipsetStrategy.detect(
            android.os.Build.HARDWARE,
            android.os.Build.BOARD,
            perPhoneProp("ro.board.platform", 0),
            perPhoneProp("ro.soc.manufacturer", 0));
    String chipset = family.id;
    boolean qrtrAvailable = family.qrtrSupported
        || new File("/dev/qrtr").exists()
        || new File("/sys/bus/qrtr").isDirectory();

    return new JSONObject()
        .put("ok", true)
        .put("code", "COMPAT_CHECK")
        .put("apiLevel", api)
        .put("moduleInstalled", moduleInstalled)
        .put("engineBinaryReady", engineBinaryReady)
        .put("imsOverrideVariant", imsVariant)
        .put("modemSlotVariant", modemVariant)
        .put("radioPowerStateMethodPresent", radioPowerStateMethodPresent)
        .put("voiceOverrideVariant", voiceVariant)
        .put("iccAuthAvailable", iccAuthAvailable)
        .put("qrtrAvailable", qrtrAvailable)
        .put("chipsetFamily", chipset)
        .put("akaOrder", family.akaOrder)
        .put("radioStrategyNote", com.smartvowificall.ims.policy.ChipsetStrategy.radioStrategyNote(family));
  }

  private static boolean hasMethod(Class<?> cls, String name, Class<?>... params) {
    try {
      cls.getMethod(name, params);
      return true;
    } catch (NoSuchMethodException e) {
      return false;
    }
  }

  private static final class Failure extends Exception {
    final String code;
    Failure(String code) {
      super(code);
      this.code = code;
    }
  }
}
