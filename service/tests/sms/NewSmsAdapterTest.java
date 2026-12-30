package com.smartvowificall.ims;
import java.util.*;
import android.telephony.ims.stub.ImsSmsImplBase;

public final class NewSmsAdapterTest {
  static int checks;
  static final class Delivery {int token;byte[] pdu;Delivery(int t,byte[] p){token=t;pdu=p;}}
  static final class Env {
    final RuntimeController rt=new RuntimeController();final NewSms sms=new NewSms(new NewMmTelFeature(rt));
    final List<String> results=new ArrayList<>();final List<Delivery> deliveries=new ArrayList<>(),reports=new ArrayList<>();
    boolean throwReceived;int throwSent=-1;
    Env(boolean ready){
      sms.sent=(t,r,ok)->{results.add(t+":"+ok);if(t==throwSent)throw new RuntimeException();};
      sms.receivedListener=(t,f,p)->{deliveries.add(new Delivery(t,p));if(throwReceived)throw new RuntimeException();};
      sms.reportListener=(t,f,p)->reports.add(new Delivery(t,p));
      if(ready){sms.onReady();drain();}
    }
    void drain(){rt.worker.runReady();rt.io.runReady();rt.worker.runReady();}
    void submit(int token,byte[] pdu){sms.sendSms(token,token,"3gpp",null,false,pdu);rt.worker.runReady();}
    void receive(int id,boolean report){sms.received(event(id,report));rt.worker.runReady();}
    void ack(int index,int result){sms.acknowledgeSms(deliveries.get(index).token,0,result);drain();}
  }
  public static void main(String[] ignored){outbound();gate();inbound();history();centre();imsRouting();System.out.println("PASS NewSmsAdapterTest: "+checks+" assertions");}
  static void imsRouting(){
    Env o2=new Env(true);
    o2.rt.binding.sim.policy.homePlmn="23410";
    o2.rt.psi="sip:service@ims.example";
    o2.sms.sendSms(1,1,"3gpp","03912143",false,submit());o2.drain();
    eq(1,o2.rt.reads);eq("03912143",o2.rt.binding.engine.centre);
    eq(o2.rt.psi,o2.rt.binding.engine.psi);
    eq(Arrays.asList("SMS_RP_ACK"),o2.rt.diagnostics);
    o2.rt.psi="";
    o2.submit(2,submit());o2.drain();
    eq(2,o2.rt.reads);eq("",o2.rt.binding.engine.psi);
    Env other=new Env(true);
    other.sms.sendSms(1,1,"3gpp","03912143",false,submit());other.drain();
    eq(0,other.rt.reads);eq("",other.rt.binding.engine.psi);
    Env changed=new Env(true);
    RuntimeController.Binding before=changed.rt.binding;
    changed.rt.switchDuringRead=true;
    changed.submit(1,submit());changed.drain();
    eq(0,before.engine.calls);eq(0,changed.rt.binding.engine.calls);
    eq(Arrays.asList("SMS_BINDING_CHANGED"),changed.rt.diagnostics);
    for(String code:Arrays.asList("SMS_SIP_401_NO_CHALLENGE","SMS_SIP_407_NO_CHALLENGE",
        "SMS_RP_TIMEOUT","SMS_PSI_INVALID","SMS_RP_ERROR_21","SMS_SIP_403","SMS_SUBMIT_UNKNOWN",
        "SMS_SIP_401 private","SMS_RP_ERROR_99999","SIP_INVITE_403")){
      Env rejected=new Env(true);rejected.rt.binding.engine.failure=new RuntimeException(code);
      rejected.submit(1,submit());rejected.drain();rejected.submit(1,submit());rejected.drain();
      eq(1,rejected.rt.binding.engine.calls);eq(Arrays.asList("1:false"),rejected.results);
      eq(Arrays.asList(code.contains("private")||code.endsWith("99999")||code.startsWith("SIP_")
          ?"SMS_SUBMIT_FAILED":code),rejected.rt.diagnostics);
    }
  }
  static byte[] submit(){return new byte[]{0x61,7,4,(byte)0x91,0x21,0x43,0,4,7,5,0,3,8,2,1,(byte)0xff};}
  static byte[] inboundPdu(){return new byte[]{0,0,4,(byte)0x91,0x21,0x43,0,4,0x62,0x21,0x10,0,0,0,0,1,(byte)0xff};}
  static Map<String,Object> event(int n,boolean report){Map<String,Object> m=new HashMap<>();m.put("smsId",String.format("%064x",n));m.put("pdu",Base64.getEncoder().encodeToString(inboundPdu()));m.put("statusReport",report);return m;}
  static void outbound(){
    Env e=new Env(true);byte[] p=submit(),expected=p.clone();e.submit(1,p);p[3]=0;eq(0,e.rt.binding.engine.calls);e.throwSent=1;e.drain();eq(1,e.rt.binding.engine.calls);check(Arrays.equals(expected,e.rt.binding.engine.pdu));eq("+447700900000",e.rt.binding.engine.centre);eq(Arrays.asList("1:true"),e.results);
    // A second fragment is its own TPDU; no destructive text reassembly/truncation.
    byte[] next=submit();next[next.length-2]=2;e.submit(2,next);e.drain();eq(2,e.rt.binding.engine.calls);check(Arrays.equals(next,e.rt.binding.engine.pdu));eq("2:true",e.results.get(1));
    e.submit(1,expected);e.drain();eq(2,e.rt.binding.engine.calls);eq(2,e.results.size());
    Env noAck=new Env(true);noAck.rt.binding.engine.sipOnly=true;noAck.submit(1,submit());noAck.drain();eq("1:false",noAck.results.get(0));
    Env error=new Env(true);error.rt.binding.engine.reject=true;error.submit(1,submit());error.drain();eq("1:false",error.results.get(0));
    Env uncertain=new Env(true);uncertain.rt.binding.engine.failure=new RuntimeException();uncertain.submit(1,submit());uncertain.drain();uncertain.drain();eq(1,uncertain.rt.binding.engine.calls);eq("1:false",uncertain.results.get(0));
  }
  static void gate(){
    Env e=new Env(true);e.rt.allowed=false;e.submit(1,submit());e.rt.allowed=true;e.drain();eq(0,e.rt.binding.engine.calls);eq("1:false",e.results.get(0));
    Env after=new Env(true);after.submit(1,submit());after.rt.allowed=false;after.drain();eq(0,after.rt.binding.engine.calls);
    Env changed=new Env(true);RuntimeController.Binding old=changed.rt.binding;changed.submit(1,submit());changed.rt.binding=new RuntimeController.Binding("SIM-B");changed.drain();eq(0,old.engine.calls);eq(0,changed.rt.binding.engine.calls);
    Env retry=new Env(true);retry.sms.sendSms(1,0,"3gpp",null,true,submit());retry.drain();eq(0,retry.rt.binding.engine.calls);
    Env invalid=new Env(true);invalid.submit(1,new byte[]{0,0});invalid.drain();eq(0,invalid.rt.binding.engine.calls);
  }
  static void inbound(){
    Env e=new Env(false);e.receive(1,false);eq(0,e.deliveries.size());e.sms.onReady();e.drain();eq(1,e.deliveries.size());check(Arrays.equals(inboundPdu(),e.deliveries.get(0).pdu));eq(0,e.rt.binding.engine.acknowledgements);
    e.receive(1,false);eq(1,e.deliveries.size());e.ack(0,ImsSmsImplBase.DELIVER_STATUS_OK);eq(1,e.rt.binding.engine.acknowledgements);eq(1,e.rt.binding.engine.lastResult);
    e.receive(1,false);e.drain();eq(1,e.deliveries.size());eq(2,e.rt.binding.engine.acknowledgements);
    e.receive(2,false);eq(2,e.deliveries.size());e.ack(1,2);eq(2,e.rt.binding.engine.lastResult);e.receive(2,false);eq(3,e.deliveries.size());
    e.sms.acknowledgeSms(e.deliveries.get(2).token,0,1,new byte[]{0,0});e.drain();check(Arrays.equals(new byte[]{0,0},e.rt.binding.engine.report));
    e.receive(3,true);eq(1,e.reports.size());eq(3,e.deliveries.size());e.sms.acknowledgeSmsReport(e.reports.get(0).token,0,1);e.drain();eq(1,e.rt.binding.engine.lastResult);
    Env failed=new Env(true);failed.throwReceived=true;failed.receive(4,false);failed.throwReceived=false;failed.receive(4,false);eq(2,failed.deliveries.size());failed.ack(1,1);failed.receive(4,false);eq(2,failed.deliveries.size());
    Env pending=new Env(false);pending.rt.binding.engine.pending.add(event(5,false));pending.sms.onReady();pending.drain();eq(1,pending.deliveries.size());
  }
  static void history(){
    Env e=new Env(true);for(int i=0;i<513;i++){e.receive(i,false);e.ack(i,1);}eq(513,e.deliveries.size());e.receive(512,false);eq(513,e.deliveries.size());
    e.rt.binding=new RuntimeController.Binding("SIM-B");e.receive(512,false);eq(514,e.deliveries.size());
    Env wrong=new Env(false);wrong.receive(1,false);wrong.rt.binding=new RuntimeController.Binding("SIM-B");wrong.sms.onReady();wrong.drain();eq(0,wrong.deliveries.size());
  }
  static void centre(){
    eq("+447700900000",com.smartvowificall.ims.sms.SmsServiceCentre.normalize("\"+447700900000\",145"));
    eq("+447700900000",com.smartvowificall.ims.sms.SmsServiceCentre.normalize("\"447700900000\", 145"));
    eq("1234",com.smartvowificall.ims.sms.SmsServiceCentre.normalize("\"1234\",129"));
    eq("+447700900000",com.smartvowificall.ims.sms.SmsServiceCentre.normalize("+447700900000"));
    for(String invalid:Arrays.asList("\"1234\",99","\"+1234\",129","1234;evil","1234\r\nX: y","","\"1234\",145 extra"))
      eq("",com.smartvowificall.ims.sms.SmsServiceCentre.normalize(invalid));
  }
  static void check(boolean v){checks++;if(!v)throw new AssertionError("condition failed");}
  static void eq(Object a,Object b){checks++;if(!a.equals(b))throw new AssertionError("expected "+a+" got "+b);}
}
