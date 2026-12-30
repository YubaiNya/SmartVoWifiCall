package com.smartvowificall.ims;

import android.telephony.SmsManager;
import android.telephony.ims.stub.ImsSmsImplBase;
import com.smartvowificall.ims.engine.EngineState;
import com.smartvowificall.ims.engine.CallFailure;
import com.smartvowificall.ims.sms.SmsServiceCentre;
import java.util.*;

/** Preserve Android's original TPDU and complete sends only after the network RP report. */
final class NewSms extends ImsSmsImplBase {
  final NewMmTelFeature feature;
  private boolean ready;
  private int nextToken = 1;
  private RuntimeController.Binding synchronizedBinding;
  private final Set<Integer> sending = new HashSet<>();
  private final LinkedHashMap<Integer, Boolean> completed = new LinkedHashMap<>();
  private final LinkedHashMap<String, Incoming> incoming = new LinkedHashMap<>();
  private final Map<Integer, Incoming> awaiting = new HashMap<>();
  private final LinkedHashMap<String, Boolean> delivered = new LinkedHashMap<>();

  NewSms(NewMmTelFeature f) { super(f.rt.binderExecutor); feature=f; }
  @Override public String getSmsFormat() { return "3gpp"; }
  @Override public void onReady() {
    feature.rt.worker.execute(() -> { ready=true; syncPending(); for(Incoming m:new ArrayList<>(incoming.values())) deliver(m); });
  }
  void registrationChanged(boolean registered) {
    feature.rt.worker.execute(() -> { if(!registered) synchronizedBinding=null; else syncPending(); });
  }
  private void syncPending() {
    RuntimeController.Binding b=feature.binding();
    if(!ready||b==null||!b.registered||synchronizedBinding==b) return;
    synchronizedBinding=b;
    feature.rt.io.execute(() -> {
      try {
        Object list=b.engine.getPendingSms().get("messages");
        if(list instanceof List) for(Object item:(List<?>)list) if(item instanceof Map) {
          @SuppressWarnings("unchecked") Map<String,Object> row=(Map<String,Object>)item;
          feature.rt.worker.execute(() -> acceptIncoming(b,row));
        }
      } catch(Exception ignored) { feature.rt.worker.execute(() -> { if(synchronizedBinding==b)synchronizedBinding=null; }); }
    });
  }
  @Override public void sendSms(int token,int ref,String format,String smsc,boolean retry,byte[] pdu) {
    final boolean allowed=feature.rt.billable(feature.slot);
    final byte[] data=pdu==null?null:pdu.clone();
    feature.rt.worker.execute(() -> {
      if(completed.containsKey(token)||!sending.add(token)) return;
      RuntimeController.Binding b=feature.binding();
      if(!allowed||!feature.rt.billable(feature.slot)||!ready||b==null||!b.registered
          ||!"3gpp".equals(format)||data==null||data.length<2||data.length>232||(data[0]&3)!=1||retry) {
        feature.rt.smsDiagnostic(feature.slot,"submit","SMS_LOCAL_REJECTED");
        complete(token,ref,false); return;
      }
      try { feature.rt.io.execute(() -> {
        boolean ok=false;
        String code = "SMS_NOT_CONFIRMED";
        try {
          if (feature.binding() != b || !feature.rt.billable(feature.slot) || !b.registered)
            throw new IllegalStateException("SMS_BINDING_CHANGED");
          SmsServiceCentre centre = SmsServiceCentre.needsAddress(smsc) || "23410".equals(b.sim.policy.homePlmn)
              ? feature.rt.readSmsc(b, smsc) : new SmsServiceCentre(smsc, "");
          if(feature.binding()!=b||!feature.rt.billable(feature.slot)||!b.registered) throw new IllegalStateException("SMS_BINDING_CHANGED");
          Map<String,Object> result=b.engine.sendSmsPdu(centre.address,data,centre.psi);
          ok=Boolean.TRUE.equals(result.get("rpAck"));
        } catch(Exception error) {
          code=CallFailure.smsCode(error.getMessage());
        }
        feature.rt.smsDiagnostic(feature.slot,"submit",ok?"SMS_RP_ACK":code);
        final boolean accepted=ok;
        feature.rt.worker.execute(() -> complete(token,ref,accepted));
      }); } catch(RuntimeException error) { complete(token,ref,false); }
    });
  }
  private void complete(int token,int ref,boolean ok) {
    if(!sending.remove(token))return;
    completed.put(token,ok);trim(completed);
    try {
      if(ok)onSendSmsResultSuccess(token,ref);
      else onSendSmsResultError(token,ref,SEND_STATUS_ERROR,SmsManager.RESULT_ERROR_GENERIC_FAILURE,RESULT_NO_NETWORK_ERROR);
    } catch(RuntimeException ignored) { }
  }
  private static final class Incoming {
    final String id,key;
    final byte[] pdu;
    final boolean report;
    RuntimeController.Binding binding;
    int token;
    Incoming(String id,String key,byte[] pdu,boolean report,RuntimeController.Binding binding) {
      this.id=id;this.key=key;this.pdu=pdu;this.report=report;this.binding=binding;
    }
  }
  void received(Map<String,Object> data) {
    RuntimeController.Binding b=feature.binding();
    Map<String,Object> copy=new HashMap<>(data);
    feature.rt.worker.execute(() -> acceptIncoming(b,copy));
  }
  private void acceptIncoming(RuntimeController.Binding b,Map<String,Object> data) {
    if(b==null||feature.binding()!=b)return;
    String id=EngineState.text(data,"smsId"),encoded=EngineState.text(data,"pdu");
    if(id==null||!id.matches("[a-f0-9]{64}")||encoded==null||encoded.length()>512)return;
    String key=b.sim.policy.simKey+":"+id;
    if(delivered.containsKey(key)) { acknowledge(b,id,DELIVER_STATUS_OK,new byte[0]); return; }
    Incoming m=incoming.get(key);
    if(m==null) {
      if(incoming.size()>=128) {acknowledge(b,id,3,new byte[0]);return;}
      try {
        byte[] pdu=Base64.getDecoder().decode(encoded);
        if(pdu.length<3||pdu.length>245||1+(pdu[0]&255)>=pdu.length)return;
        m=new Incoming(id,key,pdu,Boolean.TRUE.equals(data.get("statusReport")),b);incoming.put(key,m);
      } catch(IllegalArgumentException ignored){return;}
    }
    m.binding=b;deliver(m);
  }
  private void deliver(Incoming m) {
    if(!ready||m.token!=0||feature.binding()!=m.binding)return;
    while(nextToken<=0||awaiting.containsKey(nextToken))nextToken=nextToken<=0?1:nextToken+1;
    int token=nextToken++;m.token=token;awaiting.put(token,m);
    try {
      if(m.report)onSmsStatusReportReceived(token,"3gpp",m.pdu.clone());
      else onSmsReceived(token,"3gpp",m.pdu.clone());
    } catch(RuntimeException error) {awaiting.remove(token);m.token=0;}
  }
  @Override public void acknowledgeSms(int token,int ref,int result) {ack(token,result,null);}
  @Override public void acknowledgeSms(int token,int ref,int result,byte[] pdu) {ack(token,result,pdu);}
  @Override public void acknowledgeSmsReport(int token,int ref,int result) {ack(token,result,null);}
  private void ack(int token,int result,byte[] report) {
    byte[] snapshot=report==null?new byte[0]:report.clone();
    feature.rt.worker.execute(() -> {
      Incoming m=awaiting.remove(token);if(m==null)return;
      m.token=0;incoming.remove(m.key);
      if(result==DELIVER_STATUS_OK) {delivered.put(m.key,true);trim(delivered);}
      acknowledge(m.binding,m.id,result,snapshot);
    });
  }
  private void acknowledge(RuntimeController.Binding b,String id,int result,byte[] report) {
    try {feature.rt.io.execute(() -> {
      try {if(feature.binding()==b)b.engine.acknowledgeSms(id,result,report);}
      catch(Exception ignored) { /* A network redelivery reuses the accepted receipt. */ }
    });}catch(RuntimeException ignored){}
  }
  private static <K,V> void trim(LinkedHashMap<K,V> m) {while(m.size()>512)m.remove(m.keySet().iterator().next());}
}
