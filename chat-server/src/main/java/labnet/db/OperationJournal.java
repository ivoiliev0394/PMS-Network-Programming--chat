package labnet.db;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import labnet.protocol.JsonCodec;
import labnet.protocol.OperationPolicy;
import java.sql.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import static labnet.db.ConversationRepository.*;
/** All writes and the reply receipt run in the same PostgreSQL transaction. No secrets/media payloads in the journal. */
public final class OperationJournal {
    @FunctionalInterface public interface Work {
        /** Performs the requested mutation represented by node n. */
        Result run(JsonNode n)throws SQLException; }
    /** Prevents construction of this operation journal utility. */
    private OperationJournal(){}
    /** Normalizes JSON node n recursively so object key order is stable. */
    private static Object canonical(JsonNode n){
        if(n.isObject()){var sorted=new TreeMap<String,Object>();n.fields().forEachRemaining(e->sorted.put(e.getKey(),canonical(e.getValue())));return sorted;}
        if(n.isArray()){var values=new ArrayList<Object>();n.forEach(v->values.add(canonical(v)));return values;}
        return n;
    }
    /** Hashes the normalized request n to identify reuse of an operation ID with different data. */
    public static String fingerprint(JsonNode n){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JsonCodec.encode(canonical(n))));}
        catch(java.security.GeneralSecurityException impossible){throw new IllegalStateException(impossible);}
    }
    /** Runs work for username's request on c or returns the recorded reply for a matching retry. */
    public static Result execute(Connection c,String username,JsonNode request,Work work)throws SQLException{
        String type=request.path("type").asText();long me=user(c,username);
        if("SYNC_EVENTS".equals(type))return Result.of(sync(c,me,request),List.of());
        UUID operation=null;String hash=null;JsonNode body=request;
        if(request.has("operationId")&&OperationPolicy.durable(type)){
            String raw=text(request,"operationId",36);
            try{operation=UUID.fromString(raw);require(operation.toString().equalsIgnoreCase(raw),"BAD_PAYLOAD");}
            catch(IllegalArgumentException invalid){throw new Rejected("BAD_PAYLOAD");}
            ObjectNode copy=((ObjectNode)request).deepCopy();copy.remove("operationId");hash=fingerprint(copy);
            // Preserve legacy durable GROUP_CREATE receipt (and its tests); generic receipt is additional.
            if(!"GROUP_CREATE".equals(type))body=copy;
            require(scalar(c,"SELECT id FROM users WHERE id=? FOR UPDATE",me)==me,"FORBIDDEN");
            try(var q=query(c,"SELECT request_hash,reply::text FROM operation_receipts WHERE user_id=? AND operation_id=?",me,operation);var rs=q.executeQuery()){
                if(rs.next()){
                    require(hash.equals(rs.getString(1)),"CLIENT_ID_CONFLICT");
                    try{return Result.replay((ObjectNode)JsonCodec.parse(rs.getString(2).getBytes(StandardCharsets.UTF_8)));}
                    catch(java.io.IOException malformed){throw new SQLException("Invalid stored reply",malformed);}
                }
            }
        }
        Result result=work.run(body);
        if(operation!=null)update(c,"INSERT INTO operation_receipts(user_id,operation_id,request_hash,reply) VALUES (?,?,?,?::jsonb)",me,operation,hash,new String(JsonCodec.encode(result.reply()),StandardCharsets.UTF_8));
        if(OperationPolicy.journals(type)&&!result.replayed()){
            var audience=new LinkedHashSet<String>();audience.add(username);audience.addAll(result.recipients());audience.addAll(result.eventRecipients());
            for(var d:result.directed())audience.add(d.recipient());
            for(String target:audience)append(c,target,type);
        }
        return result;
    }
    /** Store only invalidation types (not message content, personal details, media keys or transient typing). */
    public static void append(Connection c,String username,String type)throws SQLException{
        update(c,"INSERT INTO account_events(user_id,event_type) SELECT id,? FROM users WHERE username=?",type,username);
        // Bounded retained history. Authoritative snapshot recovery works even when an old cursor is gone.
        update(c,"""
            DELETE FROM account_events WHERE user_id=(SELECT id FROM users WHERE username=?) AND id < coalesce(
              (SELECT id FROM account_events WHERE user_id=(SELECT id FROM users WHERE username=?) ORDER BY id DESC OFFSET 4095 LIMIT 1),0)
            """,username,username);
    }
    /** Records presence changes on c for the distinct recipients of events. */
    public static List<Directed> journalPresence(Connection c,List<Directed> events)throws SQLException{
        for(String target:events.stream().map(Directed::recipient).distinct().toList())append(c,target,"PRESENCE_CHANGED");return events;
    }
    /** Reads a checkpoint or a page of changes for user me from c according to request n. */
    private static ObjectNode sync(Connection c,long me,JsonNode n)throws SQLException{
        fields(n,"afterEventId","checkpoint");require(!n.has("checkpoint")||n.path("checkpoint").isBoolean(),"BAD_PAYLOAD");
        long latest=scalar(c,"SELECT coalesce(max(id),0) FROM account_events WHERE user_id=?",me);
        var out=JsonCodec.object("SYNC_EVENTS").put("latestEventId",latest);var items=out.putArray("items");
        if(n.path("checkpoint").asBoolean()){require(!n.has("afterEventId"),"BAD_PAYLOAD");return out.put("nextEventId",latest).put("hasMore",false).put("snapshotRequired",true);}
        var after=n.get("afterEventId");require(after!=null&&after.isIntegralNumber()&&after.canConvertToLong()&&after.asLong()>=0,"BAD_PAYLOAD");long cursor=after.asLong(),next=cursor;
        long oldest=scalar(c,"SELECT coalesce(min(id),0) FROM account_events WHERE user_id=?",me);
        boolean reset=cursor>latest||(cursor>0&&oldest>cursor);if(reset)return out.put("nextEventId",latest).put("hasMore",false).put("snapshotRequired",true);
        boolean more=false;try(var q=query(c,"SELECT id,event_type,created_at FROM account_events WHERE user_id=? AND id>? ORDER BY id LIMIT 101",me,cursor);var rs=q.executeQuery()){
            while(rs.next()){if(items.size()==100){more=true;break;}next=rs.getLong(1);items.addObject().put("id",next).put("type",rs.getString(2)).put("createdAt",rs.getObject(3,java.time.OffsetDateTime.class).toString());}
        }return out.put("nextEventId",next).put("hasMore",more).put("snapshotRequired",false);
    }
}
