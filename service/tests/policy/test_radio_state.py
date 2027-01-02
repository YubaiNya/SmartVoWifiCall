"""Exercise actual RootIdentityMain radio-read methods with AOSP-shaped Binder replies.

The mock deliberately keeps physical power OFF while the voice-service override
reports IN_SERVICE (AOSP CTS testSetVoiceServiceStateOverride). No device calls.
"""
import os
import pathlib
import re
import subprocess
import tempfile

ROOT = pathlib.Path(__file__).resolve().parents[2]
APP = ROOT / "app/src/main/java/com/smartvowificall/ims"
JAVA = pathlib.Path(os.environ.get("JAVA_HOME", r"C:\Program Files\Eclipse Adoptium\jdk-21.0.10.7-hotspot")) / "bin"
source = (APP / "root/RootIdentityMain.java").read_text(encoding="utf-8")

def method(name):
    match = re.search(r"  private static (?:boolean|int) " + name + r"\([^\n]*\)(?: throws Exception)? \{", source)
    if not match:
        return ""
    start = source.index("{", match.start())
    depth = 1
    end = start + 1
    while depth:
        if source[end] == "{": depth += 1
        if source[end] == "}": depth -= 1
        end += 1
    return source[match.start():end]

methods = "\n".join(method(name) for name in [
    "isModemEnabledForSlot", "isSubRadioOn", "physicalRadioState", "radioState", "radioOffConfirmed"])
assert method("radioState"), "Production radio selector missing"
harness = r'''
import com.smartvowificall.ims.policy.*;
import com.smartvowificall.ims.network.*;
import java.util.*;
public final class RadioStateAdapterTest {
  static final String RADIO_METHOD_MODEM="modem", RADIO_METHOD_SUB="radio_sub";
  static String leaseMethod=RADIO_METHOD_SUB;
  static Object physical=1;
  static boolean voiceOverride, modemEnabled=true, modemApi=true, physicalApi=true;
  static int legacyReads, physicalReads, writes;
  static final class TelephonyManager {
    static final int RADIO_POWER_OFF=0, RADIO_POWER_ON=1, RADIO_POWER_UNAVAILABLE=2;
  }
  static final class Failure extends Exception { Failure(String code) { super(code); } }
  static final class Identity { int phoneId=1, slotId=1, subId=71; }
  static String bootId="boot-a";
  static String radioBootId(){return bootId;}
  static final class JSONObject {
    boolean confirmed;String savedBoot="";
    boolean optBoolean(String key,boolean fallback){return confirmed;}
    String optString(String key){return savedBoot;}
  }
  static String currentLeaseRadioMethod(int slot) { return leaseMethod; }
  static Object binderCall(String service,String iface,String method,Class<?>[] types,Object[] args) throws Exception {
    if (method.equals("getRadioPowerState")) {
      if (!physicalApi) throw new NoSuchMethodException();
      if (!Integer.valueOf(1).equals(args[0])) throw new AssertionError("Power read used subId instead of phone index");
      physicalReads++; return physical;
    }
    if (method.equals("isModemEnabledForSlot")) {
      if (!modemApi) throw new NoSuchMethodException();
      return modemEnabled;
    }
    if (method.startsWith("isRadioOn")) {
      legacyReads++;
      // AOSP PhoneInterfaceManager derives this from the merged ServiceState.
      return voiceOverride || Integer.valueOf(1).equals(physical);
    }
    throw new AssertionError("Unexpected Binder operation");
  }
  static final class Radio implements ExclusiveRadio.Backend {
    boolean lease, restore, confirmed;
    public int state() throws Exception { return radioState(new Identity()); }
    public boolean hasLease() { return lease; }
    public void saveLease(boolean on) { lease=true;restore=on;confirmed=false; }
    public boolean restoreOn() { return restore; }
    public boolean offConfirmed() { return confirmed; }
    public void confirmOff() { confirmed=true; }
    public void power(boolean on) { writes++;physical=on?1:0; }
    public void forget() { lease=false;confirmed=false; }
  }
  static void require(boolean ok,String why) { if(!ok)throw new AssertionError(why); }
  public static void main(String[] args) throws Exception {
    require(!radioOffConfirmed(null),"Absent lease cannot confirm OFF");
    JSONObject journal=new JSONObject();journal.confirmed=true;
    require(!radioOffConfirmed(journal),"Legacy lease needs a fresh physical OFF observation");
    journal.savedBoot=bootId;
    require(radioOffConfirmed(journal),"Same-boot confirmation must survive process restart");
    bootId="boot-b";
    require(!radioOffConfirmed(journal),"Device reboot must not look like an external ON conflict");
    journal.savedBoot=bootId;journal.confirmed=false;
    require(!radioOffConfirmed(journal),"Unconfirmed lease remains pending in current boot");
    Radio radio=new Radio();
    require(ExclusiveRadio.hold(radio),"Initial physical OFF must succeed");
    VoiceServiceOverride display=new VoiceServiceOverride();
    display.synchronize(true,false,v -> voiceOverride=v);
    InterfaceSnapshot.Builder inventory=new InterfaceSnapshot.Builder();
    InterfaceSnapshot.MutableEntry tun=inventory.entry("wfctun0");
    tun.up=true;tun.tunDevice=true;tun.address("198.19.0.1");
    PolicyEngine.Sim sim=new PolicyEngine.Sim("synthetic-sim",71,1,true,"23433");
    Map<Integer,PolicyEngine.AppliedOverride> applied=Collections.singletonMap(1,
        new PolicyEngine.AppliedOverride(sim.simKey,71,1,"wfctun0"));
    for(int cycle=0;cycle<24;cycle++) {
      boolean held=ExclusiveRadio.hold(radio);
      PolicyEngine.Plan plan=PolicyEngine.evaluate(held?Collections.singletonList(sim):Collections.emptyList(),
          Collections.singletonMap(sim.simKey,"wfctun0"),inventory.build(),applied,false);
      require(plan.actions.isEmpty(),"REGISTERED -> voice override -> false RADIO_ON -> CLEAR (restart loop)");
    }
    require(writes==1,"A voice override caused redundant RF power commands");
    require(legacyReads==0,"Merged ServiceState must not be used as a power sensor");
    require(physicalReads>0,"No physical state was read");
    for(Object invalid:new Object[]{2,-1,9,null,Boolean.FALSE,"0"}) {
      physical=invalid;int prior=writes;
      try { ExclusiveRadio.hold(new Radio());throw new AssertionError("Unknown power treated as OFF"); }
      catch(Failure expected) { require(writes==prior,"Unknown state changed RF"); }
    }
    physical=0;physicalApi=false;
    try { radio.state();throw new AssertionError("Unavailable API fell back to service state"); }
    catch(NoSuchMethodException expected) { }
    physicalApi=true;physical=1;
    require(radio.state()==ExclusiveRadio.ON,"Actual RF ON hidden by stale lease");
    physical=0;leaseMethod=RADIO_METHOD_MODEM;modemEnabled=false;
    require(radio.state()==ExclusiveRadio.OFF,"Existing modem lease regressed");
    modemApi=false;
    require(radio.state()==ExclusiveRadio.OFF,"Missing modem API must use physical power");
    require(legacyReads==0,"Unsafe service-state fallback was invoked");
    System.out.println("PASS radio adapter: 24 registered cycles preserved; physical ON/unknown/API/slot/modem boundaries checked");
  }
'''
harness += methods + "\n}\n"
with tempfile.TemporaryDirectory(prefix="radio-state-host-") as directory:
    build=pathlib.Path(directory)
    test=build/"RadioStateAdapterTest.java";test.write_text(harness,encoding="utf-8")
    sources=[APP/"policy/ExclusiveRadio.java",APP/"policy/VoiceServiceOverride.java",
             APP/"policy/PolicyEngine.java",APP/"network/InterfaceSnapshot.java",APP/"network/TunEgress.java",test]
    subprocess.run([str(JAVA/"javac.exe"),"--release","8","-encoding","UTF-8","-d",str(build),*map(str,sources)],check=True)
    subprocess.run([str(JAVA/"java.exe"),"-cp",str(build),"RadioStateAdapterTest"],check=True,timeout=15)

# Exercise the real supervisor boundary: a daemon error must reach the policy loop,
# while an accepted asynchronous OFF request remains a normal pending result.
supervisor = (APP / "RootSupervisor.java").read_text(encoding="utf-8")
# A resident daemon from an older APK returns INVALID_ARGUMENT for new identity modes.
# The app must fall back to the updated helper and replace that daemon.
assert '"INVALID_ARGUMENT".equals(code)' in supervisor
assert 'triggerDaemonBootstrapAsync(true)' in supervisor
assert 'app_process*com.smartvowificall.ims.root.RootDaemonMain*)' in supervisor
start = supervisor.index("  boolean holdRadio(Sim sim) throws Exception {")
end = supervisor.index("\n  void verifyRadioOff", start)
hold_method = supervisor[start:end]
response_harness = r'''
import java.io.IOException;
import java.util.*;
public final class RadioHoldResponseTest {
  static final class JSONObject {
    final Map<String,Object> values=new HashMap<>();
    JSONObject put(String k,Object v){values.put(k,v);return this;}
    boolean optBoolean(String k){return Boolean.TRUE.equals(values.get(k));}
    String optString(String k,String fallback){return values.get(k) instanceof String?(String)values.get(k):fallback;}
  }
  static final class Policy {int subId=71,slotId=1;String simKey="synthetic",homePlmn="00101";}
  static final class Sim {Policy policy=new Policy();}
  final Map<Integer,String> radioLeaseMethods=new HashMap<>();
  JSONObject response;
  JSONObject identityCall(String... args){return response;}
  static void require(boolean ok,String why){if(!ok)throw new AssertionError(why);}
  public static void main(String[] args)throws Exception{
    RadioHoldResponseTest adapter=new RadioHoldResponseTest(); Sim sim=new Sim();
    for(String code:new String[]{"RADIO_CONTROL_OVERRIDDEN","CALL_ACTIVE","RADIO_STATE_UNKNOWN"}){
      adapter.response=new JSONObject().put("ok",false).put("code",code);
      try{adapter.holdRadio(sim);throw new AssertionError("Daemon error swallowed: "+code);}
      catch(IOException expected){require(code.equals(expected.getMessage()),"Failure code lost");}
    }
    require(adapter.radioLeaseMethods.isEmpty(),"Rejected response mutated capability state");
    adapter.response=new JSONObject().put("ok",true).put("radioOff",false).put("radioLeaseMethod","radio_sub");
    require(!adapter.holdRadio(sim),"Pending RF change accepted as OFF");
    adapter.response.put("radioOff",true);
    require(adapter.holdRadio(sim),"Confirmed OFF rejected");
    require("radio_sub".equals(adapter.radioLeaseMethods.get(1)),"Radio method lost");
    System.out.println("PASS supervisor radio response propagation, pending and confirmed OFF");
  }
'''+hold_method+"\n}\n"
with tempfile.TemporaryDirectory(prefix="radio-supervisor-host-") as directory:
    build=pathlib.Path(directory)
    test=build/"RadioHoldResponseTest.java";test.write_text(response_harness,encoding="utf-8")
    subprocess.run([str(JAVA/"javac.exe"),"--release","8","-encoding","UTF-8","-d",str(build),str(test)],check=True)
    subprocess.run([str(JAVA/"java.exe"),"-cp",str(build),"RadioHoldResponseTest"],check=True,timeout=15)

# Run the controller's actual override handler with durable-store and cleanup faults.
# This catches an unsafe throw through tick's outer deregistration handler during a call.
controller = (APP / "RuntimeController.java").read_text(encoding="utf-8")
start = controller.index("          try {\n            off = root.holdRadio(sim);")
end = controller.index("          nextRadioOff.put(slotId, off);", start)
pause_handler = controller[start:end]
pause_harness = r'''
import java.io.IOException;
import java.util.*;
import com.smartvowificall.ims.policy.FallbackPolicy;
public final class RadioPauseControllerTest {
  boolean paused,failCommit,failCleanup,dropped;
  String status="";
  final List<String> effects=new ArrayList<>();
  final Map<Integer,Object> bindings=new HashMap<>(),applied=new HashMap<>(),
      staleSlotSince=new HashMap<>(),lastSlotIdentity=new HashMap<>(),lastRebindNanos=new HashMap<>();
  final Set<Integer> fallbackReleasedSlots=new HashSet<>();
  final class Prefs {
    Prefs edit(){return this;}
    Prefs putBoolean(String key,boolean value){if(!key.equals("slot_enabled.0")||value)throw new AssertionError();return this;}
    Prefs putString(String key,String value){if(!key.equals("radio_pause.0")||!value.equals("RADIO_CONTROL_OVERRIDDEN"))throw new AssertionError();return this;}
    boolean commit(){effects.add("persist");if(failCommit)return false;paused=true;return true;}
  }
  final Prefs prefs=new Prefs();
  static class Sim {}
  final class Root {
    boolean holdRadio(Sim sim)throws IOException{throw new IOException("RADIO_CONTROL_OVERRIDDEN");}
    void releaseRadio(int slot){effects.add("release");}
  }
  final Root root=new Root();
  final class Events {void record(String level,String category,String message){effects.add("event");}}
  final Events events=new Events();
  final class Fallback {void resetSlot(int slot){effects.add("reset");}}
  final Fallback fallback=new Fallback();
  void clearSlot(int slot,boolean keep,String reason)throws IOException{
    if(keep||!paused)throw new AssertionError("Cleanup before durable pause");
    effects.add("clear");if(failCleanup)throw new IOException("CLEANUP_FAILED");bindings.remove(slot);
  }
  void deregisterAndRestoreSlot(Sim sim){effects.add("restore");}
  static String safeCode(Exception error){return error.getMessage();}
  void tick(boolean calls){
    try {
      for(int slotId=0;slotId<1;slotId++){
        Sim sim=new Sim();boolean off;
'''+pause_handler+r'''
      }
    }catch(Exception error){dropped=true;}
  }
  static void require(boolean value,String why){if(!value)throw new AssertionError(why);}
  public static void main(String[] args){
    RadioPauseControllerTest busy=new RadioPauseControllerTest();busy.bindings.put(0,new Object());busy.tick(true);
    require(!busy.dropped&&!busy.paused&&busy.effects.isEmpty()&&busy.bindings.size()==1,
        "Active call must not reach cleanup or outer deregistration handler");
    RadioPauseControllerTest idle=new RadioPauseControllerTest();idle.bindings.put(0,new Object());idle.tick(false);
    require(idle.paused&&!idle.dropped&&idle.bindings.isEmpty(),"Idle conflict pauses the slot and cleans up");
    require(idle.effects.equals(Arrays.asList("persist","event","clear","restore","release","reset")),"Pause must precede cleanup");
    RadioPauseControllerTest store=new RadioPauseControllerTest();store.failCommit=true;store.tick(false);
    require(store.dropped&&!store.paused&&store.effects.equals(Arrays.asList("persist")),"Storage failure must precede cleanup");
    RadioPauseControllerTest cleanup=new RadioPauseControllerTest();cleanup.bindings.put(0,new Object());cleanup.failCleanup=true;cleanup.tick(false);
    require(cleanup.dropped&&cleanup.paused&&!cleanup.effects.contains("release"),"Cleanup failure retains durable pause");
    System.out.println("PASS controller radio override: active-call deferral, persistent pause, storage/cleanup failures");
  }
}
'''
with tempfile.TemporaryDirectory(prefix="radio-controller-host-") as directory:
    build=pathlib.Path(directory)
    test=build/"RadioPauseControllerTest.java";test.write_text(pause_harness,encoding="utf-8")
    subprocess.run([str(JAVA/"javac.exe"),"--release","8","-encoding","UTF-8","-d",str(build),
                    str(APP/"policy/FallbackPolicy.java"),str(test)],check=True)
    subprocess.run([str(JAVA/"java.exe"),"-cp",str(build),"RadioPauseControllerTest"],check=True,timeout=15)
