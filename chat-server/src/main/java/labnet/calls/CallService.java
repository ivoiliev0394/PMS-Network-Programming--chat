package labnet.calls;

import labnet.db.ConversationRepository;
import labnet.store.PostgresChatStore;
import labnet.protocol.JsonCodec;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.SQLException;
import java.util.*;
import java.util.function.BiConsumer;
import java.time.*;

/** Invoked on the serialized StoreGateway writer. UDP forwarding never accesses JDBC. */
public final class CallService implements AutoCloseable {
    private static final long INVITE_NANOS=60_000_000_000L;
    private static final class Call {
        final UUID id;final long chat;final String initiator,media;final Set<String> invited;
        final Map<String,UUID> joined=new LinkedHashMap<>();final Set<String> declined=new HashSet<>();
        final long until=System.nanoTime()+INVITE_NANOS;boolean expired;
        RecordingConsent consent;CallRecording recording;UUID startOperation;
        /** Stores the call ID, chat, initiator and media mode with a snapshot of invited users. */
        Call(UUID id,long chat,String initiator,String media,List<String> invited){this.id=id;this.chat=chat;this.initiator=initiator;this.media=media;this.invited=Set.copyOf(invited);}
    }
    private final PostgresChatStore db;private final SecureMediaRelay relay;private final BiConsumer<String,ObjectNode> event;
    private final Map<UUID,Call> calls=new LinkedHashMap<>();
    private record Active(UUID endpoint,UUID device){}
    private final java.util.concurrent.ConcurrentMap<String,Active> activeEndpoints=new java.util.concurrent.ConcurrentHashMap<>();
    private final Set<String> disconnected=java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Revokes the user's matching device endpoint on disconnect and queues cleanup without blocking the selector
     * on database work. */
    public void markDisconnected(String user,UUID device){Active active=activeEndpoints.get(user);if(active!=null&&active.device().equals(device)&&activeEndpoints.remove(user,active)){relay.remove(active.endpoint());disconnected.add(user);}}
    /** Connects call persistence, the media relay and the outgoing event callback. */
    public CallService(PostgresChatStore db,SecureMediaRelay relay,BiConsumer<String,ObjectNode> event){this.db=db;this.relay=relay;this.event=event;}
    /** Returns the UDP port advertised by the media relay. */
    public int port(){return relay.port();}
    /** Rejects an invalid operation with the supplied protocol code. */
    private static void require(boolean valid,String code){if(!valid)throw new ConversationRepository.Rejected(code);}
    /** Parses a UUID from the JSON node and maps malformed input to a protocol rejection. */
    private static UUID uuid(JsonNode node){try{return UUID.fromString(node.asText());}catch(IllegalArgumentException ex){throw new ConversationRepository.Rejected("BAD_PAYLOAD");}}
    /** Checks whether user is awaiting disconnect cleanup or has already joined a call. */
    private boolean busy(String user){return disconnected.contains(user)||calls.values().stream().anyMatch(c->c.joined.containsKey(user));}
    /** Creates a signaling payload of the given type with call c's shared metadata. */
    private ObjectNode base(String type,Call c){return JsonCodec.object(type).put("callId",c.id.toString()).put("chatId",c.chat).put("media",c.media).put("initiator",c.initiator);}
    /** Registers the endpoint from key for actor's device in call c and returns the media grant. */
    private ObjectNode grant(Call c,String actor,UUID device,SecureMediaRelay.Credentials key){
        c.joined.put(actor,key.endpoint());activeEndpoints.put(actor,new Active(key.endpoint(),device));
        try{return base("CALL_JOINED",c).put("endpoint",key.endpoint().toString()).put("up",HexFormat.of().formatHex(key.up())).put("down",HexFormat.of().formatHex(key.down())).put("port",port());}
        finally{Arrays.fill(key.up(),(byte)0);Arrays.fill(key.down(),(byte)0);}
    }
    /** Processes a signaling request in the context of the authenticated user and device. */
    public synchronized ObjectNode operation(String user,UUID device,JsonNode request)throws SQLException {
        String op=request.path("type").asText();
        if("CALL_START".equals(op)){
            require(JsonCodec.onlyFields(request,Set.of("type","chatId","media","operationId"))&&request.path("chatId").isIntegralNumber()&&request.path("chatId").canConvertToLong(),"BAD_PAYLOAD");
            long chat=request.path("chatId").asLong();String media=request.path("media").asText();require(chat>0,"BAD_PAYLOAD");
            UUID operation=request.has("operationId")?uuid(request.path("operationId")):null;
            if(busy(user)||calls.size()>=16){
                // Only a live, same-device replay may bypass the busy check, never a new call.
                Call previous=calls.values().stream().filter(c->user.equals(c.initiator)&&Objects.equals(c.startOperation,operation)&&operation!=null).findFirst().orElse(null);
                require(previous!=null,"CALL_BUSY");require(previous.chat==chat&&previous.media.equals(media),"CLIENT_ID_CONFLICT");
                Active active=activeEndpoints.get(user);require(active!=null&&active.device().equals(device),"CALL_OTHER_DEVICE");return grant(previous,user,device,relay.credentials(active.endpoint()));
            }
            var started=db.startCall(user,chat,media,operation);require(!started.replay(),"CALL_ENDED");Call c=new Call(started.id(),chat,user,media,started.participants());c.startOperation=operation;
            final SecureMediaRelay.Credentials credentials;
            try{credentials=relay.add(c.id);}catch(RuntimeException capacity){db.endCall(c.id);throw new ConversationRepository.Rejected("CALL_BUSY");}
            calls.put(c.id,c);var reply=grant(c,user,device,credentials);
            for(var n:started.notifications())event.accept(n.recipient(),n.event());
            for(String target:c.invited)if(!target.equals(user))event.accept(target,base("CALL_INVITE",c));
            state(c);return reply;
        }
        require(JsonCodec.onlyFields(request,"CALL_RECORD_CONSENT".equals(op)?Set.of("type","callId","consentId","allow"):Set.of("type","callId")),"BAD_PAYLOAD");
        UUID callId=uuid(request.path("callId"));Call c=calls.get(callId);
        if(c==null&&Set.of("CALL_LEAVE","CALL_END").contains(op)&&db.callMayRepeat(user,callId,"CALL_END".equals(op)))return JsonCodec.object("OK");
        require(c!=null&&c.invited.contains(user),"CALL_NOT_FOUND");
        Active owner=activeEndpoints.get(user);
        if(c.joined.containsKey(user))require(owner!=null&&owner.device().equals(device),"CALL_OTHER_DEVICE");
        switch(op){
            case "CALL_RECORD_REQUEST" -> {
                require(c.joined.containsKey(user)&&c.joined.size()>=2&&c.consent==null&&c.recording==null,"RECORDING_BUSY");
                c.consent=new RecordingConsent(c.joined.keySet(),System.nanoTime());
                var ask=base("CALL_RECORD_REQUEST",c).put("consentId",c.consent.id().toString()).put("requester",user);
                for(String participant:c.joined.keySet())event.accept(participant,ask);
                return JsonCodec.object("OK");
            }
            case "CALL_RECORD_CONSENT" -> {
                require(c.joined.containsKey(user)&&c.consent!=null&&request.path("allow").isBoolean(),"FORBIDDEN");
                boolean allow=request.path("allow").asBoolean();require(c.consent.vote(user,uuid(request.path("consentId")),allow,System.nanoTime()),"RECORDING_STALE");
                if(!allow){stopRecording(c,"CONSENT_DENIED");return JsonCodec.object("OK");}
                if(c.consent.approved()&&c.recording==null){var roster=new LinkedHashMap<UUID,String>();c.joined.forEach((name,endpoint)->roster.put(endpoint,name));
                    try{c.recording=relay.startRecording(c.id,c.consent.id(),roster);}catch(RuntimeException failure){stopRecording(c,"RECORDING_FAILED");throw new ConversationRepository.Rejected("RECORDING_BUSY");}
                    var capture=c.recording;var recipients=List.copyOf(c.joined.keySet());
                    capture.completed().whenComplete((saved,failure)->{
                        var finished=base("CALL_RECORD_SAVED",c).put("recordingId",capture.id().toString()).put("saved",failure==null);
                        for(String participant:recipients)event.accept(participant,finished);
                    });
                    recordingState(c,true,"RECORDING");
                }return JsonCodec.object("OK");
            }
            case "CALL_RECORD_STOP" -> {require(c.joined.containsKey(user),"FORBIDDEN");stopRecording(c,"CONSENT_REVOKED");return JsonCodec.object("OK");}
            case "CALL_JOIN" -> {
                if(c.joined.containsKey(user))return grant(c,user,device,relay.credentials(c.joined.get(user)));
                require(!c.expired&&System.nanoTime()<c.until&&!busy(user)&&!c.declined.contains(user),"CALL_BUSY");
                final SecureMediaRelay.Credentials credentials;
                try{credentials=relay.add(c.id);}catch(RuntimeException ex){throw new ConversationRepository.Rejected("CALL_BUSY");}
                try{db.joinCall(user,c.id,c.chat);}catch(SQLException|RuntimeException ex){relay.remove(credentials.endpoint());throw ex;}
                stopRecording(c,"ROSTER_CHANGED");var reply=grant(c,user,device,credentials);state(c);return reply;
            }
            case "CALL_LEAVE" -> {leave(c,user);return JsonCodec.object("OK");}
            case "CALL_END" -> {require(c.initiator.equals(user),"FORBIDDEN");end(c);return JsonCodec.object("OK");}
            default -> throw new ConversationRepository.Rejected("BAD_TYPE");
        }
    }
    /** Publishes the active flag and recording status reason to participants in call c. */
    private void recordingState(Call c,boolean active,String reason){
        var update=base("CALL_RECORD_STATE",c).put("active",active).put("reason",reason);
        if(c.consent!=null)update.put("recordingId",c.consent.id().toString());
        for(String target:c.joined.keySet())event.accept(target,update);
    }
    /** Stops recording for call c, announces the reason and clears pending consent. */
    private void stopRecording(Call c,String reason){if(c.consent==null&&c.recording==null)return;relay.stopRecording(c.id,reason);recordingState(c,false,reason);if(c.consent!=null)c.consent.cancel();c.consent=null;c.recording=null;}
    /** Broadcasts the current member and endpoint roster for call c. */
    private void state(Call c){
        var members=new LinkedHashMap<String,String>();c.joined.forEach((name,id)->members.put(name,id.toString()));
        var update=base("CALL_STATE",c);update.set("participants",JsonCodec.tree(members));
        for(String target:c.invited)event.accept(target,update);
    }
    /** Removes user from call c and stops any recording affected by the membership change. */
    private void leave(Call c,String user)throws SQLException {
        if(c.joined.containsKey(user))stopRecording(c,"PARTICIPANT_LEFT");
        UUID endpoint=c.joined.remove(user);if(endpoint!=null){activeEndpoints.remove(user);relay.remove(endpoint); }c.declined.add(user);
        try{db.leaveCall(user,c.id);}finally{
            if(c.joined.isEmpty() || (c.joined.size()==1 && (c.expired||c.invited.size()<=c.declined.size()+1)))end(c);else state(c);
        }
    }
    /** Ends call c, releases its media endpoints and notifies participants. */
    private void end(Call c)throws SQLException {
        stopRecording(c,"CALL_ENDED");calls.remove(c.id);c.joined.forEach((user,endpoint)->{activeEndpoints.remove(user);relay.remove(endpoint);});c.joined.clear();
        for(String target:c.invited)event.accept(target,base("CALL_ENDED",c));db.endCall(c.id);
    }
    /** Removes user from joined calls after a disconnect. */
    public synchronized void disconnected(String user)throws SQLException {
        for(Call c:List.copyOf(calls.values()))if(c.joined.containsKey(user))leave(c,user);
    }
    /** Ends affected calls when the user's request n changes access through group removal, departure, deletion,
     * blocking or contact removal. */
    public synchronized void permissionChanged(String user,JsonNode n)throws SQLException {
        String op=n.path("type").asText();long chat=n.path("chatId").asLong();String target=n.path("username").asText();
        for(Call c:List.copyOf(calls.values())) {
            if(Set.of("GROUP_REMOVE","GROUP_LEAVE","GROUP_DELETE").contains(op)&&c.chat==chat ||
               Set.of("BLOCK","CONTACT_REMOVE").contains(op)&&c.invited.contains(user)&&c.invited.contains(target))end(c);
        }
    }
    /** Processes pending disconnects and time-dependent call transitions. */
    public synchronized void tick()throws SQLException {
        for(String user:List.copyOf(disconnected)) { disconnected(user);disconnected.remove(user); }
        long now=System.nanoTime();for(Call c:List.copyOf(calls.values())){
            if(c.consent!=null&&(c.consent.expired(now)||c.recording!=null&&!c.recording.accepting()))stopRecording(c,c.recording==null?"CONSENT_EXPIRED":c.recording.reason());
        }
        for(Call c:List.copyOf(calls.values()))if(!c.expired&&now>=c.until){
            if(c.joined.size()<2){end(c);continue;}
            db.expireCallInvitations(c.id);c.expired=true;
            for(String target:c.invited)if(!c.joined.containsKey(target))event.accept(target,base("CALL_ENDED",c));
            if(c.joined.size()<2)end(c);
        }
    }
    /** Closes the relay and clears in-memory calls, endpoints and pending disconnects. */
    @Override public synchronized void close(){relay.close();calls.clear();activeEndpoints.clear();disconnected.clear();}
}
