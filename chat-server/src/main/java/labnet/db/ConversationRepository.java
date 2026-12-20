package labnet.db;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import labnet.Frame;
import labnet.protocol.*;
import java.sql.*;
import java.time.OffsetDateTime;
import java.util.*;
import java.security.MessageDigest;
import java.util.regex.Pattern;

/** Real-account operations. Called only on the serialized StoreGateway writer, one transaction per request. */
public final class ConversationRepository {
    /**
     * What one request produced: the reply, a stored message for {@code recipients}, one event for
     * {@code eventRecipients} and (Step 10) events for one recipient each, such as notifications.
     */
    public record Result(ObjectNode reply, ChatMessage message, List<String> recipients, ObjectNode event, List<String> eventRecipients,
                         List<Directed> directed,boolean replayed) {
        /** Combines a fresh reply, message and event with their respective recipients and individually directed
         * updates. */
        public Result(ObjectNode reply,ChatMessage message,List<String> recipients,ObjectNode event,List<String> eventRecipients,List<Directed> directed){this(reply,message,recipients,event,eventRecipients,directed,false);}
        /** Returns a stored reply marked as replayed so prior deliveries need not be repeated. */
        public static Result replay(ObjectNode reply){return new Result(reply,null,List.of(),null,List.of(),List.of(),true);}
        /** Builds a reply with message and event recipient lists but no directed updates. */
        public Result(ObjectNode reply,ChatMessage message,List<String> recipients,ObjectNode event,List<String> eventRecipients) { this(reply,message,recipients,event,eventRecipients,List.of()); }
        /** Builds a reply carrying only the message and its recipients. */
        public Result(ObjectNode reply,ChatMessage message,List<String> recipients) { this(reply,message,recipients,null,List.of()); }
        /** Step 10: a reply plus events for single recipients. */
        public static Result of(ObjectNode reply,List<Directed> directed) { return new Result(reply,null,List.of(),null,List.of(),List.copyOf(directed)); }
        /** Returns a result with more directed updates appended to the current list. */
        public Result with(List<Directed> more) {
            var all=new ArrayList<>(directed); all.addAll(more);
            return new Result(reply,message,recipients,event,eventRecipients,List.copyOf(all));
        }
    }
    /** Step 10: an EVENT_JSON body for one user; sent only if that user has a live protocol-2 session. */
    public record Directed(String recipient, ObjectNode event) {}
    public static final class Rejected extends RuntimeException {
        public final String code;
        /** Carries a protocol rejection code without constructing a stack trace. */
        public Rejected(String code) { super(code, null, false, false); this.code=code; }
    }
    // Package-private: the Step 10 repositories validate and query the same way.
    /** Rejects the operation with code when ok is false. */
    static void require(boolean ok, String code) { if (!ok) throw new Rejected(code); }
    /** Reads a required nonblank text field from n, rejecting NUL characters and values longer than max. */
    static String text(JsonNode n, String field, int max) {
        var v=n.get(field); require(v!=null && v.isTextual(),"BAD_PAYLOAD");
        String s=v.asText(); require(!s.isBlank() && s.length()<=max && s.indexOf(0)<0,"BAD_PAYLOAD"); return s;
    }
    /** Reads an optional text field from n with the given maximum length, preserving null. */
    private static String optional(JsonNode n,String field,int max) {
        var v=n.get(field); if(v==null || v.isNull())return null;
        require(v.isTextual() && v.asText().length()<=max && v.asText().indexOf(0)<0,"BAD_PAYLOAD");
        return v.asText().isBlank()?null:v.asText().strip();
    }
    /** Parses the request's date field as a UTC calendar day for search, including the upper boundary day. */
    private static java.time.LocalDate searchDate(JsonNode n,String field){
        if(!n.has(field))return null;
        String raw=text(n,field,10);require(raw.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"),"BAD_PAYLOAD");
        try{var date=java.time.LocalDate.parse(raw);require(date.getYear()>=1,"BAD_PAYLOAD");return date;}
        catch(java.time.DateTimeException invalid){throw new Rejected("BAD_PAYLOAD");}
    }
    /** Requires field in n to be a positive integer representable as a long. */
    static long number(JsonNode n,String field) {
        var v=n.get(field); require(v!=null && v.isIntegralNumber() && v.canConvertToLong() && v.longValue()>0,"BAD_PAYLOAD"); return v.longValue();
    }
    /** Restricts node n to the listed fields and the operation type. */
    static void fields(JsonNode n,String... fields) {
        var allowed=new HashSet<>(List.of(fields)); allowed.add("type"); require(JsonCodec.onlyFields(n,allowed),"BAD_PAYLOAD");
    }
    /** Prepares sql on connection c and binds args in positional order. */
    static PreparedStatement query(Connection c,String sql,Object... args) throws SQLException {
        var p=c.prepareStatement(sql);
        try { for(int i=0;i<args.length;i++) p.setObject(i+1,args[i]); return p; }
        catch(SQLException ex) { p.close(); throw ex; }
    }
    /** Executes sql with args on c and returns the affected row count. */
    static int update(Connection c,String sql,Object... args) throws SQLException {
        try(var p=query(c,sql,args)) { return p.executeUpdate(); }
    }
    /** Reads the first numeric value from sql with args on c, defaulting to zero when no row matches. */
    static long scalar(Connection c,String sql,Object... args) throws SQLException {
        try(var p=query(c,sql,args);var rs=p.executeQuery()) { return rs.next()?rs.getLong(1):0; }
    }
    /** Reads the first string from sql with args on c, returning null when no row matches. */
    static String string(Connection c,String sql,Object... args) throws SQLException {
        try(var p=query(c,sql,args);var rs=p.executeQuery()) { return rs.next()?rs.getString(1):null; }
    }
    /** Validates name and resolves the user ID on connection c. */
    static long user(Connection c,String name) throws SQLException {
        require(Frame.validName(name),"BAD_PAYLOAD");
        long id=scalar(c,"SELECT id FROM users WHERE username=? AND password_hash IS NOT NULL AND disabled_at IS NULL",name);
        require(id>0,"NO_SUCH_USER"); return id;
    }
    /** Resolves the username in n on c and rejects a reference to the caller me. */
    private static long other(Connection c,JsonNode n,long me) throws SQLException {
        long id=user(c,text(n,"username",24)); require(me!=id,"BAD_PAYLOAD"); return id;
    }
    /** Checks on c whether a has blocked b or b has blocked a. */
    private static boolean blocked(Connection c,long a,long b) throws SQLException {
        return scalar(c,"SELECT count(*) FROM contact_blocks WHERE (blocker_id=? AND blocked_id=?) OR (blocker_id=? AND blocked_id=?)",a,b,b,a)>0;
    }
    /** Requires distinct users a and b to be unblocked mutual contacts on c. */
    private static void contact(Connection c,long a,long b) throws SQLException {
        require(a!=b && !blocked(c,a,b) && scalar(c,"SELECT count(*) FROM contacts WHERE status='ACCEPTED' AND ((owner_id=? AND contact_id=?) OR (owner_id=? AND contact_id=?))",a,b,b,a)==2,"CONTACT_REQUIRED");
    }
    // Profile visibility and private messaging are separate permissions (NEP 4.1.6).
    /** Builds the SQL predicate for private messaging between sender and recipient expressions. */
    private static String privatePermission(String sender, String recipient) {
        return """
            (%1$s <> %2$s
             AND EXISTS (SELECT 1 FROM users dst WHERE dst.id=%2$s AND dst.password_hash IS NOT NULL AND dst.disabled_at IS NULL)
             AND NOT EXISTS (SELECT 1 FROM contact_blocks b WHERE (b.blocker_id=%1$s AND b.blocked_id=%2$s) OR (b.blocker_id=%2$s AND b.blocked_id=%1$s))
             AND EXISTS (SELECT 1 FROM contacts co WHERE co.owner_id=%1$s AND co.contact_id=%2$s AND co.status='ACCEPTED')
             AND EXISTS (SELECT 1 FROM contacts co WHERE co.owner_id=%2$s AND co.contact_id=%1$s AND co.status='ACCEPTED'))
            """.formatted(sender, recipient);
    }
    /** Checks on c whether viewer me may see target's profile. */
    private static boolean profileAllowed(Connection c,long me,long target) throws SQLException {
        if(me==target)return true;
        if(blocked(c,me,target))return false;
        String visibility=string(c,"SELECT profile_visibility FROM user_profiles WHERE user_id=?",target);
        if("EVERYONE".equals(visibility))return true;
        return "CONTACTS".equals(visibility) && scalar(c,"SELECT count(*) FROM contacts WHERE status='ACCEPTED' AND ((owner_id=? AND contact_id=?) OR (owner_id=? AND contact_id=?))",me,target,target,me)==2;
    }
    private static final String PROFILE_ROW="SELECT u.username,p.first_name,p.last_name,p.email,p.birth_date::text AS birth_date,p.about,coalesce(p.profile_visibility,'CONTACTS') AS profile_visibility FROM users u LEFT JOIN user_profiles p ON p.user_id=u.id WHERE u.id=?";
    /** Enforces private messaging permissions between me and them on connection c. */
    private static void privateAccess(Connection c,long me,long them) throws SQLException {
        require(scalar(c,"SELECT CASE WHEN "+privatePermission("actor.sender_id","actor.recipient_id")+
                " THEN 1 ELSE 0 END FROM (SELECT cast(? AS bigint) AS sender_id, cast(? AS bigint) AS recipient_id) actor",me,them)==1,"CONTACT_REQUIRED");
    }
    /** Requires membership and returns the role of user me in chat on c. */
    private static String role(Connection c,long chat,long me) throws SQLException {
        String role=string(c,"SELECT role FROM chat_members WHERE chat_id=? AND user_id=?",chat,me);
        require(role!=null,"FORBIDDEN"); return role;
    }
    /** Checks that chat is a group and returns the caller's role using connection c. */
    private static String group(Connection c,long chat,long me) throws SQLException {
        String role=role(c,chat,me);
        require(scalar(c,"SELECT count(*) FROM chats WHERE id=? AND type='GROUP' AND system_key IS NULL",chat)==1,"FORBIDDEN"); return role;
    }
    /** Reads an allowed invitation setting for user on connection c. */
    static boolean allows(Connection c,long user,String setting)throws SQLException{
        require(Set.of("allow_calls","allow_group_add").contains(setting),"BAD_PAYLOAD");
        return scalar(c,"SELECT count(*) FROM user_profiles WHERE user_id=? AND NOT "+setting,user)==0;
    }
    /** Verifies that me can send to chat on c, including private conversation restrictions. */
    static void canSend(Connection c,long chat,long me) throws SQLException {
        role(c,chat,me);
        try(var p=query(c,"SELECT type,private_low,private_high FROM chats WHERE id=?",chat);var rs=p.executeQuery()) {
            require(rs.next(),"FORBIDDEN");
            if("PRIVATE".equals(rs.getString(1))) privateAccess(c,me,rs.getLong(2)==me?rs.getLong(3):rs.getLong(2));
        }
    }
    /** Also used by {@link AttachmentRepository#download}: a file can be downloaded only through a visible message. */
    static String visibleMessage(String alias,String user) {
        return "("+alias+".deleted_at IS NULL AND "+alias+".id>coalesce((SELECT s.cleared_through_id FROM chat_settings s WHERE s.chat_id="+alias+".chat_id AND s.user_id="+user+"),0) AND NOT EXISTS (SELECT 1 FROM message_hidden h WHERE h.message_id="+alias+".id AND h.user_id="+user+"))";
    }
    /** Resolves message id to a chat visible to me on connection c. */
    private static long visibleChat(Connection c,long me,long id) throws SQLException {
        long chat=scalar(c,"SELECT m.chat_id FROM messages m CROSS JOIN (SELECT cast(? AS bigint) AS uid) actor WHERE m.id=? AND "+visibleMessage("m","actor.uid"),me,id);role(c,chat,me);return chat;
    }
    /** Wraps response node n without scheduling a message delivery. */
    private static Result reply(ObjectNode n) { return new Result(n,null,List.of()); }
    /** Creates a protocol success response. */
    private static ObjectNode ok() { return JsonCodec.object("OK"); }
    /** Executes sql with args on c and maps each result row by column label. */
    static List<Map<String,Object>> rows(Connection c,String sql,Object... args) throws SQLException {
        List<Map<String,Object>> list=new ArrayList<>();
        try(var p=query(c,sql,args);var rs=p.executeQuery()) {
            var md=rs.getMetaData();
            while(rs.next()) {
                var row=new LinkedHashMap<String,Object>();
                for(int i=1;i<=md.getColumnCount();i++) {Object v=rs.getObject(i); row.put(md.getColumnLabel(i),v instanceof java.sql.Timestamp ts ? ts.toInstant().toString() : v instanceof OffsetDateTime? v.toString():v);}
                list.add(row);
            }
        }
        return list;
    }
    /** Builds a response of the requested type from the rows returned by sql and args on c. */
    private static Result list(Connection c,String type,String sql,Object... args) throws SQLException {
        ObjectNode n=JsonCodec.object(type); n.set("items",JsonCodec.tree(rows(c,sql,args))); return reply(n);
    }
    /** Cursor pages keep every response below the frame budget, even with Unicode descriptions. */
    private static String afterName(JsonNode n){if(!n.has("afterName"))return "";var v=n.get("afterName");require(v.isTextual()&&Frame.validName(v.asText()),"BAD_PAYLOAD");return v.asText();}
    /** Fits up to 50 rows in the byte budget of out under field. Uses the last retained row's cursor column when
     * more remain. */
    private static Result page(ObjectNode out,String field,List<Map<String,Object>> rows,String cursor){
        var keep=new ArrayList<Map<String,Object>>();int budget=52000-JsonCodec.encode(out).length;
        for(var row:rows){int size=JsonCodec.encode(row).length+1;if(keep.size()==50||size>budget)break;keep.add(row);budget-=size;}
        require(rows.isEmpty()||!keep.isEmpty(),"RESULT_TOO_LARGE");out.set(field,JsonCodec.tree(keep));
        boolean more=keep.size()<rows.size();out.put("hasMore",more);if(more)out.set("nextCursor",JsonCodec.tree(keep.getLast().get(cursor)));return reply(out);
    }
    /** Dispatches request n as username within the caller's transaction on c. */
    public Result execute(Connection c,String username,JsonNode n) throws SQLException {
        long me=user(c,username);
        String op=n.path("type").asText();
        switch(op) {
            case "OUTBOX_SCOPE" -> {
                fields(n);
                return reply(JsonCodec.object("OUTBOX_SCOPE").put("scope",string(c,"SELECT retry_scope::text FROM users WHERE id=?",me)));
            }
            case "PROFILE_PHOTO_GET", "PROFILE_PHOTO_SET", "GROUP_PHOTO_GET", "GROUP_PHOTO_SET" -> {
                boolean groupPhoto=op.startsWith("GROUP_"), set=op.endsWith("_SET");
                long target;
                if (groupPhoto) {
                    fields(n,set?new String[]{"chatId","photo"}:new String[]{"chatId"});
                    target=number(n,"chatId");
                    String memberRole=group(c,target,me);
                    if(set) require(!memberRole.equals("MEMBER"),"FORBIDDEN");
                } else {
                    fields(n,set?new String[]{"photo"}:new String[]{"username"});
                    target=set||!n.has("username")?me:user(c,text(n,"username",24));
                    require(profileAllowed(c,me,target),"FORBIDDEN");
                }
                String table=groupPhoto?"chats":"user_profiles", key=groupPhoto?"id":"user_id";
                if(set) {
                    var photo=n.get("photo"); require(photo!=null&&(photo.isNull()||photo.isTextual()),"BAD_PAYLOAD");
                    String value=null;
                    if(!photo.isNull()) {
                        try { value=labnet.media.ChatPhoto.validate(photo.asText()); }
                        catch(java.io.IOException|IllegalArgumentException ex) { throw new Rejected("BAD_PAYLOAD"); }
                    }
                    if(!groupPhoto) update(c,"INSERT INTO user_profiles(user_id) VALUES (?) ON CONFLICT(user_id) DO NOTHING",me);
                    require(update(c,"UPDATE "+table+" SET photo_data=? WHERE "+key+"=?",value,target)==1,"FAILED");
                }
                String value=string(c,"SELECT photo_data FROM "+table+" WHERE "+key+"=?",target);
                var result=JsonCodec.object("PHOTO");
                if(value==null) result.putNull("photo"); else result.put("photo",value);
                // Send only an invalidation, never the photo bytes, to current members.
                // Each client retrieves the photo through the existing membership-checked GET.
                if(groupPhoto && set) return new Result(result,null,List.of(),
                        JsonCodec.object("GROUP_PHOTO_CHANGED").put("chatId",target),members(c,target));
                return reply(result);
            }
            case "PRIVACY_GET", "PRIVACY_SET" -> {
                if(op.equals("PRIVACY_SET")){
                    fields(n,"allowCalls","allowGroupAdd");require(n.path("allowCalls").isBoolean()&&n.path("allowGroupAdd").isBoolean(),"BAD_PAYLOAD");
                    update(c,"INSERT INTO user_profiles(user_id,allow_calls,allow_group_add) VALUES (?,?,?) ON CONFLICT(user_id) DO UPDATE SET allow_calls=excluded.allow_calls,allow_group_add=excluded.allow_group_add",me,n.path("allowCalls").asBoolean(),n.path("allowGroupAdd").asBoolean());
                }else fields(n);
                return reply(JsonCodec.object("PRIVACY").put("allowCalls",allows(c,me,"allow_calls")).put("allowGroupAdd",allows(c,me,"allow_group_add")));
            }
            case "PROFILE_GET" -> {
                fields(n,"username"); long target=n.has("username")?user(c,text(n,"username",24)):me;
                if(target!=me) {
                    require(!blocked(c,me,target),"FORBIDDEN");
                    String visibility=string(c,"SELECT profile_visibility FROM user_profiles WHERE user_id=?",target);
                    require(!"NOBODY".equals(visibility),"FORBIDDEN");
                    require(profileAllowed(c,me,target),"CONTACT_REQUIRED");
                }
                return list(c,"PROFILE",PROFILE_ROW,target);
            }
            case "PROFILE_SUMMARY" -> {
                fields(n,"username"); long target=other(c,n,me);
                boolean allowed=profileAllowed(c,me,target), isBlocked=blocked(c,me,target);
                ObjectNode result=JsonCodec.object("PROFILE_SUMMARY").put("username",n.path("username").asText()).put("can_view",allowed);
                result.put("can_open",scalar(c,"SELECT CASE WHEN "+privatePermission("actor.sender_id","actor.recipient_id")+" THEN 1 ELSE 0 END FROM (SELECT cast(? AS bigint) AS sender_id,cast(? AS bigint) AS recipient_id) actor",me,target)==1);
                result.put("can_request",!isBlocked && scalar(c,"SELECT count(*) FROM contacts WHERE owner_id=? AND contact_id=? AND status IN ('PENDING','ACCEPTED')",me,target)==0);
                if(allowed) result.set("profile",JsonCodec.tree(rows(c,PROFILE_ROW,target).getFirst()));
                return reply(result);
            }
            case "PROFILE_UPDATE" -> {
                fields(n,"firstName","lastName","email","birthDate","about","visibility");
                String first=optional(n,"firstName",64), last=optional(n,"lastName",64), email=optional(n,"email",254), about=optional(n,"about",500);
                require(email==null || email.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+"),"BAD_PAYLOAD");
                String date=optional(n,"birthDate",10); java.sql.Date birth=null;
                if(date!=null) try { var parsed=java.time.LocalDate.parse(date); require(!parsed.isAfter(java.time.LocalDate.now()),"BAD_PAYLOAD"); birth=java.sql.Date.valueOf(parsed); } catch(java.time.DateTimeException invalid){throw new Rejected("BAD_PAYLOAD");}
                String visibility=text(n,"visibility",10); require(Set.of("EVERYONE","CONTACTS","NOBODY").contains(visibility),"BAD_PAYLOAD");
                require(email==null || scalar(c,"SELECT count(*) FROM user_profiles WHERE lower(email)=lower(?) AND user_id<>?",email,me)==0,"EMAIL_EXISTS");
                var seen=PRESENCE.audiences(c,me);   // Step 10: the visibility also decides who sees the presence
                require(update(c,"""
                    INSERT INTO user_profiles(user_id,first_name,last_name,email,birth_date,about,profile_visibility)
                    VALUES (?,?,?,?,?,?,?) ON CONFLICT(user_id) DO UPDATE SET first_name=excluded.first_name,
                    last_name=excluded.last_name,email=excluded.email,birth_date=excluded.birth_date,about=excluded.about,
                    profile_visibility=excluded.profile_visibility,updated_at=now()""",me,first,last,email,birth,about,visibility)==1,"FAILED");
                var peers=new ArrayList<String>();
                try(var q=query(c,"SELECT DISTINCT u.username FROM chats pc JOIN users u ON u.id=CASE WHEN pc.private_low=? THEN pc.private_high ELSE pc.private_low END WHERE pc.type='PRIVATE' AND (pc.private_low=? OR pc.private_high=?)",me,me,me);var rs=q.executeQuery()) {while(rs.next())peers.add(rs.getString(1));}
                var saved=JsonCodec.object("PROFILE"); saved.set("items",JsonCodec.tree(rows(c,PROFILE_ROW,me)));
                return new Result(saved,null,List.of(),JsonCodec.object("CHAT_CHANGED"),List.copyOf(peers)).with(PRESENCE.revealed(c,seen));
            }
            case "SEARCH_USERS" -> {
                fields(n,"prefix"); String prefix=text(n,"prefix",24); require(Frame.validName(prefix),"BAD_PAYLOAD");
                return list(c,"USERS", "SELECT u.username, "+privatePermission("actor.sender_id","u.id")+
                        " AS can_open, (NOT EXISTS (SELECT 1 FROM contacts co WHERE co.owner_id=actor.sender_id AND co.contact_id=u.id AND co.status IN ('PENDING','ACCEPTED')) AND NOT EXISTS (SELECT 1 FROM contact_blocks cb WHERE (cb.blocker_id=actor.sender_id AND cb.blocked_id=u.id) OR (cb.blocker_id=u.id AND cb.blocked_id=actor.sender_id))) AS can_request FROM users u CROSS JOIN (SELECT cast(? AS bigint) AS sender_id) actor WHERE u.id<>actor.sender_id AND u.password_hash IS NOT NULL AND u.disabled_at IS NULL AND left(lower(u.username),length(?))=lower(?) ORDER BY u.username LIMIT 100",me,prefix,prefix);
            }
            case "CONTACTS" -> { fields(n,"afterName"); return page(JsonCodec.object("CONTACTS"),"items",rows(c,"""
                SELECT u.username, co.status, (co.requested_by=co.owner_id) AS outgoing, co.category_id, cat.name AS category
                FROM contacts co JOIN users u ON u.id=co.contact_id LEFT JOIN contact_categories cat ON cat.id=co.category_id
                WHERE co.owner_id=? AND u.username>? ORDER BY u.username LIMIT 51""",me,afterName(n)),"username"); }
            case "CONTACT_REQUEST", "CONTACT_ACCEPT", "CONTACT_DECLINE", "CONTACT_REMOVE", "BLOCK", "UNBLOCK" -> {
                fields(n,"username"); long them=other(c,n,me);
                var seen=PRESENCE.audiences(c,me,them);   // Step 10: who could see whom before the change
                if(op.equals("BLOCK")) {
                    update(c,"INSERT INTO contact_blocks(blocker_id,blocked_id) VALUES (?,?) ON CONFLICT DO NOTHING",me,them);
                    update(c,"DELETE FROM contacts WHERE (owner_id=? AND contact_id=?) OR (owner_id=? AND contact_id=?)",me,them,them,me);
                } else if(op.equals("UNBLOCK")) update(c,"DELETE FROM contact_blocks WHERE blocker_id=? AND blocked_id=?",me,them);
                else if(op.equals("CONTACT_REMOVE")) update(c,"DELETE FROM contacts WHERE (owner_id=? AND contact_id=?) OR (owner_id=? AND contact_id=?)",me,them,them,me);
                else {
                    require(!blocked(c,me,them),"FORBIDDEN");
                    if(op.equals("CONTACT_REQUEST")) {
                        require(scalar(c,"SELECT count(*) FROM contacts WHERE owner_id=? AND contact_id=? AND status IN ('PENDING','ACCEPTED')",me,them)==0,"CONTACT_EXISTS");
                        for(long a:new long[]{me,them}) update(c,"INSERT INTO contacts(owner_id,contact_id,status,requested_by) VALUES (?,?,'PENDING',?) ON CONFLICT(owner_id,contact_id) DO UPDATE SET status='PENDING',requested_by=excluded.requested_by,responded_at=NULL",a,a==me?them:me,me);
                    } else {
                        require(scalar(c,"SELECT count(*) FROM contacts WHERE owner_id=? AND contact_id=? AND status='PENDING' AND requested_by=?",me,them,them)==1,"FORBIDDEN");
                        update(c,"UPDATE contacts SET status=?,responded_at=now() WHERE (owner_id=? AND contact_id=?) OR (owner_id=? AND contact_id=?)",op.equals("CONTACT_ACCEPT")?"ACCEPTED":"DECLINED",me,them,them,me);
                        if(op.equals("CONTACT_ACCEPT")) {long chat=new ChatRepository().findOrCreatePrivate(c,me,them);update(c,"UPDATE chat_settings SET archived=false WHERE chat_id=? AND user_id IN (?,?)",chat,me,them);}
                    }
                }
                var result=new Result(ok(),null,List.of(),JsonCodec.object("CHAT_CHANGED"),List.of(username,n.path("username").asText()))
                        .with(PRESENCE.revealed(c,seen));
                // Step 10: a new request and an accepted one notify the other user (CONTACT_REQUEST).
                if(op.equals("CONTACT_REQUEST")) return result.with(NOTIFY.forContact(c,me,username,them,username+" sent you a contact request"));
                if(op.equals("CONTACT_ACCEPT")) return result.with(NOTIFY.forContact(c,me,username,them,username+" accepted your contact request"));
                return result;
            }
            case "BLOCKS" -> { fields(n,"afterName"); return page(JsonCodec.object("BLOCKS"),"items",rows(c,"SELECT u.username FROM contact_blocks b JOIN users u ON u.id=b.blocked_id WHERE b.blocker_id=? AND u.username>? ORDER BY u.username LIMIT 51",me,afterName(n)),"username"); }
            case "CATEGORIES" -> { fields(n,"afterId"); return page(JsonCodec.object("CATEGORIES"),"items",rows(c,"SELECT id,name FROM contact_categories WHERE owner_id=? AND id>? ORDER BY id LIMIT 51",me,n.has("afterId")?number(n,"afterId"):0L),"id"); }
            case "CATEGORY_CREATE" -> { fields(n,"name"); String name=text(n,"name",50).strip(); long id=scalar(c,"INSERT INTO contact_categories(owner_id,name) VALUES (?,?) ON CONFLICT DO NOTHING RETURNING id",me,name); require(id>0,"CATEGORY_EXISTS"); return reply(ok().put("categoryId",id)); }
            case "CATEGORY_RENAME" -> { fields(n,"categoryId","name"); require(update(c,"UPDATE contact_categories SET name=? WHERE id=? AND owner_id=?",text(n,"name",50).strip(),number(n,"categoryId"),me)==1,"FORBIDDEN"); return reply(ok()); }
            case "CATEGORY_DELETE" -> { fields(n,"categoryId"); require(update(c,"DELETE FROM contact_categories WHERE id=? AND owner_id=?",number(n,"categoryId"),me)==1,"FORBIDDEN"); return reply(ok()); }
            case "CATEGORY_MOVE" -> {
                fields(n,"username","categoryId"); long them=other(c,n,me); Long cat=n.path("categoryId").isNull()?null:number(n,"categoryId");
                require(cat==null || scalar(c,"SELECT count(*) FROM contact_categories WHERE id=? AND owner_id=?",cat,me)==1,"FORBIDDEN");
                require(update(c,"UPDATE contacts SET category_id=? WHERE owner_id=? AND contact_id=? AND status='ACCEPTED'",cat,me,them)==1,"FORBIDDEN"); return reply(ok());
            }
            // Step 10: also the other user of a private chat (peer), the unread counter and muting
            // ("forever", an ISO time, or null). Unread = my receipts without read_at among the messages I can see.
            case "CHAT_LIST" -> { fields(n,"beforeId"); return page(JsonCodec.object("CHAT_LIST"),"items",rows(c,"""
                SELECT c.id,c.type,coalesce(c.title,u.username) AS title,cm.role,c.description,(c.system_key IS NOT NULL) AS is_system,
                       CASE WHEN c.type<>'PRIVATE' THEN true ELSE %s END AS can_send,
                       CASE WHEN c.type='PRIVATE' THEN u.username END AS peer,
                       (SELECT count(*) FROM message_receipts r JOIN messages m ON m.id=r.message_id
                         WHERE r.user_id=cm.user_id AND r.read_at IS NULL AND m.chat_id=c.id AND m.deleted_at IS NULL
                           AND m.id>coalesce(cs.cleared_through_id,0)
                           AND NOT EXISTS (SELECT 1 FROM message_hidden h WHERE h.message_id=m.id AND h.user_id=cm.user_id)) AS unread,
                       CASE WHEN cs.muted_until='infinity' THEN 'forever'
                            WHEN cs.muted_until>now() THEN to_char(cs.muted_until AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS"Z"') END AS muted_until
                FROM chats c JOIN chat_members cm ON cm.chat_id=c.id
                LEFT JOIN users u ON u.id=CASE WHEN c.private_low=cm.user_id THEN c.private_high ELSE c.private_low END
                LEFT JOIN chat_settings cs ON cs.chat_id=c.id AND cs.user_id=cm.user_id
                WHERE cm.user_id=? AND c.id<? AND (c.type<>'PRIVATE' OR NOT coalesce(cs.archived,false)) ORDER BY c.id DESC LIMIT 51""".formatted(privatePermission("cm.user_id","u.id")),me,n.has("beforeId")?number(n,"beforeId"):Long.MAX_VALUE),"id"); }
            case "PRIVATE_OPEN" -> {
                fields(n,"username"); long them=other(c,n,me); privateAccess(c,me,them);
                var seen=PRESENCE.audiences(c,me,them);   // Step 10: a new private chat can show presence
                long chat=new ChatRepository().findOrCreatePrivate(c,me,them); update(c,"UPDATE chat_settings SET archived=false WHERE chat_id=? AND user_id=?",chat,me); return new Result(ok().put("chatId",chat),null,List.of(),JsonCodec.object("CHAT_CHANGED"),List.of(username,n.path("username").asText())).with(PRESENCE.revealed(c,seen));
            }
            case "GROUP_CREATE" -> {
                fields(n,"title","description","operationId"); String title=text(n,"title",100); String description=n.has("description")?text(n,"description",500):null;
                UUID operationId=null;String fingerprint=null;
                if(n.has("operationId")) {
                    String raw=text(n,"operationId",36);
                    try{operationId=UUID.fromString(raw);require(operationId.toString().equalsIgnoreCase(raw),"BAD_PAYLOAD");}
                    catch(IllegalArgumentException ex){throw new Rejected("BAD_PAYLOAD");}
                    try{fingerprint=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JsonCodec.encode(Arrays.asList(title,description))));}
                    catch(java.security.GeneralSecurityException ex){throw new IllegalStateException(ex);}
                    // A row lock serializes even two server processes using the same account/operation ID.
                    require(scalar(c,"SELECT id FROM users WHERE id=? FOR UPDATE",me)==me,"FORBIDDEN");
                    long prior=scalar(c,"SELECT chat_id FROM group_create_requests WHERE user_id=? AND operation_id=?",me,operationId);
                    if(prior>0){require(fingerprint.equals(string(c,"SELECT request_hash FROM group_create_requests WHERE user_id=? AND operation_id=?",me,operationId)),"CLIENT_ID_CONFLICT");return reply(ok().put("chatId",prior));}
                }
                long chat=scalar(c,"INSERT INTO chats(type,title,description,created_by) VALUES ('GROUP',?,?,?) RETURNING id",title,description,me);
                new ChatRepository().join(c,chat,me,"OWNER");
                if(operationId!=null)update(c,"INSERT INTO group_create_requests(user_id,operation_id,request_hash,chat_id) VALUES (?,?,?,?)",me,operationId,fingerprint,chat);
                return reply(ok().put("chatId",chat));
            }
            case "GROUP_DELETE" -> {
                fields(n,"chatId"); long chat=number(n,"chatId"); require(group(c,chat,me).equals("OWNER"),"FORBIDDEN");
                var recipients=members(c,chat);
                String title=string(c,"SELECT title FROM chats WHERE id=?",chat);
                require(update(c,"DELETE FROM chats WHERE id=? AND type='GROUP' AND system_key IS NULL",chat)==1,"FORBIDDEN");
                // Step 10: the chat is gone, so this GROUP_CHANGE notification has no chat id.
                return new Result(ok(),null,List.of(),JsonCodec.object("CHAT_CHANGED"),recipients)
                        .with(NOTIFY.forGroup(c,null,me,username+" deleted the group “"+title+"”",recipients));
            }
            case "MENTION_SUGGEST" -> {
                fields(n,"chatId","prefix");long chat=number(n,"chatId");canSend(c,chat,me);
                var prefix=n.get("prefix");require(prefix!=null&&prefix.isTextual()&&prefix.asText().matches("[A-Za-z0-9_-]{0,24}"),"BAD_PAYLOAD");
                return list(c,"MENTION_SUGGEST","SELECT u.username FROM chat_members cm JOIN users u ON u.id=cm.user_id WHERE cm.chat_id=? AND left(lower(u.username),length(?))=lower(?) ORDER BY u.username LIMIT 10",chat,prefix.asText(),prefix.asText());
            }
            case "CHAT_ACTIVITY" -> {
                fields(n,"chatId","activity");long chat=number(n,"chatId");canSend(c,chat,me);
                String activity=text(n,"activity",12);require(Set.of("TYPING","RECORDING","STOP").contains(activity),"BAD_PAYLOAD");
                var recipients=members(c,chat).stream().filter(name->!username.equals(name)).toList();
                return new Result(ok(),null,List.of(),JsonCodec.object("CHAT_ACTIVITY").put("chatId",chat).put("username",username).put("activity",activity),recipients);
            }
            case "GROUP_MEMBERS" -> { fields(n,"chatId","afterName"); long chat=number(n,"chatId"); role(c,chat,me); return page(JsonCodec.object("GROUP_MEMBERS"),"items",rows(c,"SELECT u.username,cm.role FROM chat_members cm JOIN users u ON u.id=cm.user_id WHERE cm.chat_id=? AND u.username>? ORDER BY u.username LIMIT 51",chat,afterName(n)),"username"); }
            case "GROUP_EDIT" -> {
                fields(n,"chatId","title","description"); long chat=number(n,"chatId"); require(!group(c,chat,me).equals("MEMBER"),"FORBIDDEN");
                update(c,"UPDATE chats SET title=?,description=? WHERE id=?",text(n,"title",100),n.has("description")?text(n,"description",500):null,chat); return groupNotice(c,chat,me,username+" edited the group",List.of());
            }
            case "GROUP_ADD", "GROUP_REMOVE", "GROUP_ROLE", "GROUP_TRANSFER", "GROUP_LEAVE" -> {
                fields(n,op.equals("GROUP_LEAVE")?new String[]{"chatId"}:op.equals("GROUP_ROLE")?new String[]{"chatId","username","role"}:new String[]{"chatId","username"});
                long chat=number(n,"chatId"); String myRole=group(c,chat,me);
                long them=op.equals("GROUP_LEAVE")?me:other(c,n,me);
                String theirRole=string(c,"SELECT role FROM chat_members WHERE chat_id=? AND user_id=?",chat,them);
                if(op.equals("GROUP_ADD")) {
                    require(!myRole.equals("MEMBER") && !blocked(c,me,them),"FORBIDDEN");
                    require(theirRole==null,"ALREADY_MEMBER");require(allows(c,them,"allow_group_add"),"PRIVACY_DENIED");
                    require(scalar(c,"SELECT count(*) FROM chat_members WHERE chat_id=?",chat)<64,"GROUP_FULL"); new ChatRepository().join(c,chat,them,"MEMBER");
                } else if(op.equals("GROUP_ROLE") || op.equals("GROUP_TRANSFER")) {
                    require(myRole.equals("OWNER") && theirRole!=null,"FORBIDDEN");
                    if(op.equals("GROUP_TRANSFER")) require(them!=me,"BAD_PAYLOAD");
                    String next=op.equals("GROUP_TRANSFER")?"OWNER":text(n,"role",8);
                    require(Set.of("OWNER","ADMIN","MEMBER").contains(next),"BAD_PAYLOAD");
                    if (theirRole.equals("OWNER") && !next.equals("OWNER"))
                        require(scalar(c,"SELECT count(*) FROM chat_members WHERE chat_id=? AND role='OWNER'",chat)>1,"LAST_OWNER");
                    update(c,"UPDATE chat_members SET role=? WHERE chat_id=? AND user_id=?",next,chat,them);
                    if(op.equals("GROUP_TRANSFER")) update(c,"UPDATE chat_members SET role='MEMBER' WHERE chat_id=? AND user_id=?",chat,me);
                } else {
                    require(theirRole!=null && (them==me || myRole.equals("OWNER") || myRole.equals("ADMIN") && theirRole.equals("MEMBER")),"FORBIDDEN");
                    if(theirRole.equals("OWNER")) require(scalar(c,"SELECT count(*) FROM chat_members WHERE chat_id=? AND role='OWNER'",chat)>1,"LAST_OWNER");
                    update(c,"DELETE FROM chat_members WHERE chat_id=? AND user_id=?",chat,them);
                }
                String target=op.equals("GROUP_LEAVE")?username:n.path("username").asText();
                String notice=switch(op) {
                    case "GROUP_ADD" -> username+" added "+target;
                    case "GROUP_REMOVE" -> username+" removed "+target;
                    case "GROUP_LEAVE" -> username+" left the group";
                    case "GROUP_TRANSFER" -> username+" transferred ownership to "+target;
                    default -> username+" changed the role of "+target;
                };
                return groupNotice(c,chat,me,notice,List.of(target));
            }
            case "CHAT_CLEAR" -> {
                fields(n,"chatId"); long chat=number(n,"chatId"); role(c,chat,me);
                require(scalar(c,"SELECT count(*) FROM chats WHERE id=? AND type='PRIVATE'",chat)==1,"FORBIDDEN");
                long cutoff=scalar(c,"SELECT coalesce(max(id),0) FROM messages WHERE chat_id=?",chat);
                update(c,"INSERT INTO chat_settings(chat_id,user_id,archived,cleared_through_id) VALUES (?,?,true,?) ON CONFLICT(chat_id,user_id) DO UPDATE SET archived=true,cleared_through_id=greatest(chat_settings.cleared_through_id,excluded.cleared_through_id),updated_at=now()",chat,me,cutoff);
                update(c,"DELETE FROM notifications WHERE user_id=? AND chat_id=? AND message_id<=?",me,chat,cutoff);   // Step 10
                return new Result(ok().put("cutoff",cutoff),null,List.of(),JsonCodec.object("CHAT_CLEARED").put("chatId",chat).put("cutoff",cutoff),List.of(username));
            }
            case "MESSAGE_HIDE" -> {
                fields(n,"messageId");long id=number(n,"messageId");long chat=scalar(c,"SELECT chat_id FROM messages WHERE id=? AND deleted_at IS NULL AND kind<>'SYSTEM'",id);role(c,chat,me);
                update(c,"INSERT INTO message_hidden(user_id,message_id) VALUES (?,?) ON CONFLICT DO NOTHING",me,id);
                update(c,"DELETE FROM notifications WHERE message_id=? AND user_id=?",id,me);   // Step 10: my mention of it goes too
                return new Result(ok(),null,List.of(),JsonCodec.object("MESSAGE_DELETED").put("messageId",id),List.of(username));
            }
            case "CHAT_HISTORY", "CHAT_SEARCH" -> {
                boolean search=op.equals("CHAT_SEARCH");
                if(search)fields(n,"chatId","beforeMessageId","limit","author","content","dateFrom","dateTo");
                else fields(n,"chatId","beforeMessageId","limit");
                long chat=number(n,"chatId"); role(c,chat,me);
                long before=n.has("beforeMessageId")?number(n,"beforeMessageId"):Long.MAX_VALUE;
                int limit=n.has("limit")?(int)Math.min(100,number(n,"limit")):20;
                var ids=new ArrayList<Long>();
                var sql=new StringBuilder("SELECT m.id FROM messages m CROSS JOIN (SELECT cast(? AS bigint) AS uid) actor WHERE m.chat_id=? AND m.id<? AND "+visibleMessage("m","actor.uid"));
                var params=new ArrayList<Object>(List.of(me,chat,before));
                if(search){
                    require(n.has("author")||n.has("content")||n.has("dateFrom")||n.has("dateTo"),"BAD_PAYLOAD");
                    if(n.has("author")){String author=text(n,"author",24);require(Frame.validName(author),"BAD_PAYLOAD");sql.append(" AND EXISTS (SELECT 1 FROM users a WHERE a.id=m.sender_id AND lower(a.username)=lower(CAST(? AS text)))");params.add(author);}
                    if(n.has("content")){sql.append(" AND strpos(lower(m.content),lower(CAST(? AS text)))>0");params.add(text(n,"content",256));}
                    var from=searchDate(n,"dateFrom");var to=searchDate(n,"dateTo");
                    require(from==null||to==null||!from.isAfter(to),"BAD_PAYLOAD");
                    if(from!=null){sql.append(" AND m.created_at>=?");params.add(from.atStartOfDay().atOffset(java.time.ZoneOffset.UTC));}
                    if(to!=null){sql.append(" AND m.created_at<?");params.add(to.plusDays(1).atStartOfDay().atOffset(java.time.ZoneOffset.UTC));}
                }
                sql.append(" ORDER BY m.id DESC LIMIT ?");params.add(limit+1);
                try(var q=query(c,sql.toString(),params.toArray());var rs=q.executeQuery()) {while(rs.next())ids.add(rs.getLong(1));}
                var page=new ArrayList<ChatMessage>(); int budget=58_000; boolean more=ids.size()>limit;
                for(int i=0;i<Math.min(ids.size(),limit);i++) {
                    ChatMessage m=message(c,ids.get(i)); int bytes=JsonCodec.encode(m).length+1;
                    if(bytes>budget){more=true;break;} budget-=bytes; page.add(m);
                }
                Collections.reverse(page); var out=JsonCodec.object("HISTORY_PAGE").put("hasMore",more); out.set("messages",JsonCodec.tree(page)); return reply(out);
            }
            case "MESSAGE_SEND" -> { return send(c,me,username,n); }
            case "MESSAGE_EDIT", "MESSAGE_REACTION", "MESSAGE_PIN" -> { return enhance(c,me,n,op); }
            case "CHAT_PINNED" -> {
                fields(n,"chatId");long chat=number(n,"chatId");role(c,chat,me);
                long id=scalar(c,"SELECT m.id FROM messages m WHERE m.chat_id=? AND m.pinned_at IS NOT NULL AND "+visibleMessage("m",Long.toString(me)),chat);
                var out=JsonCodec.object("CHAT_PINNED");if(id>0)out.set("message",JsonCodec.tree(message(c,id)));return reply(out);
            }
            case "MESSAGE_DELETE" -> {
                fields(n,"messageId"); long id=number(n,"messageId");
                long chat=scalar(c,"SELECT chat_id FROM messages WHERE id=? AND sender_id=? AND kind IN ('TEXT','FILE','VOICE')",id,me); role(c,chat,me);
                update(c,"UPDATE messages SET deleted_at=coalesce(deleted_at,now()) WHERE id=? AND sender_id=?",id,me);
                // Step 10: the row stays (soft delete), so the stored mentions with its text are removed here.
                update(c,"DELETE FROM notifications WHERE message_id=?",id);
                return new Result(ok(),null,List.of(),JsonCodec.object("MESSAGE_DELETED").put("messageId",id),members(c,chat));
            }
            case "MESSAGE_ACK" -> {
                fields(n,"messageId","read"); long id=number(n,"messageId"); require(n.path("read").isBoolean(),"BAD_PAYLOAD");
                long chat=visibleChat(c,me,id);
                int updated=update(c,"UPDATE message_receipts SET delivered_at=coalesce(delivered_at,now()), read_at=CASE WHEN ? THEN coalesce(read_at,now()) ELSE read_at END WHERE message_id=? AND user_id=?",n.path("read").asBoolean(),id,me);
                if(updated==0) {
                    // Current members can see older history even if they were not recipients at send time.
                    // Only that visible historical case is a no-op; do not invent receipts or send an event.
                    require(scalar(c,"""
                        SELECT count(*) FROM messages m
                        JOIN chat_members cm ON cm.chat_id=m.chat_id AND cm.user_id=?
                        WHERE m.id=? AND m.sender_id<>cm.user_id AND m.client_message_id IS NOT NULL
                          AND m.created_at<cm.joined_at AND m.kind IN ('TEXT','FILE','VOICE')
                        """,me,id)==1,"FORBIDDEN");
                    return reply(ok());
                }
                require(updated==1,"FORBIDDEN");
                String sender=string(c,"SELECT u.username FROM messages m JOIN users u ON u.id=m.sender_id JOIN chat_members cm ON cm.chat_id=m.chat_id AND cm.user_id=u.id WHERE m.id=?",id);
                return new Result(ok(),null,List.of(),JsonCodec.object("RECEIPT").put("messageId",id).put("state",receiptState(c,id)),sender==null?List.of():List.of(sender));
            }
            case "MESSAGE_DETAILS" -> {
                fields(n,"messageId","afterName"); long id=number(n,"messageId"); long chat=visibleChat(c,me,id);
                ObjectNode out=JsonCodec.object("MESSAGE_DETAILS");
                out.set("quotes",JsonCodec.tree(rows(c,"SELECT quoted_message_id,quoted_excerpt FROM message_quotes WHERE message_id=? ORDER BY position",id)));
                out.set("mentions",JsonCodec.tree(rows(c,"SELECT u.username FROM message_mentions mm JOIN users u ON u.id=mm.user_id WHERE mm.message_id=?",id)));
                out.put("forwarded",scalar(c,"SELECT count(*) FROM message_forwards WHERE message_id=?",id)>0); return page(out,"receipts",rows(c,"SELECT u.username,r.delivered_at,r.read_at FROM message_receipts r JOIN users u ON u.id=r.user_id WHERE r.message_id=? AND u.username>? ORDER BY u.username LIMIT 51",id,afterName(n)),"username");
            }
            // Step 10: settings, the notification list and chat muting.
            default -> { return NOTIFY.execute(c,me,n); }
        }
    }
    private static final NotificationRepository NOTIFY=new NotificationRepository();
    private static final PresenceRepository PRESENCE=new PresenceRepository();
    private static final Pattern MENTION=Pattern.compile("(?<![A-Za-z0-9_@-])@([A-Za-z0-9_-]{1,24})(?![A-Za-z0-9_-])");
    /** Builds updated snapshots for the supplied message IDs on c, excluding recipients who hid or cleared the
     * messages. */
    private static Result enhancementEvents(Connection c,Collection<Long> ids) throws SQLException {
        var events=new ArrayList<Directed>();
        for(long id:ids){
            ChatMessage m=message(c,id);var event=JsonCodec.object("MESSAGE_UPDATED");event.set("message",JsonCodec.tree(m));
            try(var q=query(c,"SELECT u.username FROM chat_members cm JOIN users u ON u.id=cm.user_id JOIN messages m ON m.chat_id=cm.chat_id WHERE m.id=? AND "+visibleMessage("m","cm.user_id"),id);var rs=q.executeQuery()){
                while(rs.next())events.add(new Directed(rs.getString(1),event));
            }
        }
        return Result.of(ok(),events);
    }
    /** Applies the requested message change op from n after checking the rights of user me on c. */
    private Result enhance(Connection c,long me,JsonNode n,String op) throws SQLException {
        if(op.equals("MESSAGE_EDIT"))fields(n,"messageId","content","revision");
        else if(op.equals("MESSAGE_REACTION"))fields(n,"messageId","emoji","active");
        else fields(n,"messageId","active");
        long id=number(n,"messageId"),chat=visibleChat(c,me,id);canSend(c,chat,me);
        require(scalar(c,"SELECT count(*) FROM messages WHERE id=? AND kind IN ('TEXT','FILE','VOICE') AND client_message_id IS NOT NULL",id)==1,"FORBIDDEN");
        var changed=new LinkedHashSet<Long>();
        if(op.equals("MESSAGE_EDIT")){
            require(scalar(c,"SELECT count(*) FROM messages WHERE id=? AND sender_id=? AND kind='TEXT'",id,me)==1,"FORBIDDEN");
            String content=text(n,"content",4096);require(Frame.bytes(content).length<=4096,"BAD_PAYLOAD");
            var rev=n.get("revision");require(rev!=null&&rev.isIntegralNumber()&&rev.canConvertToLong()&&rev.longValue()>=0,"BAD_PAYLOAD");
            if(content.equals(string(c,"SELECT content FROM messages WHERE id=?",id)))return reply(ok());
            require(update(c,"UPDATE messages SET content=?,edited_at=now(),revision=revision+1 WHERE id=? AND revision=?",content,id,rev.longValue())==1,"EDIT_CONFLICT");
            update(c,"DELETE FROM message_mentions WHERE message_id=?",id);
            var matcher=MENTION.matcher(content);
            while(matcher.find())update(c,"INSERT INTO message_mentions(message_id,user_id) SELECT ?,u.id FROM users u JOIN chat_members cm ON cm.user_id=u.id WHERE cm.chat_id=? AND u.username=? ON CONFLICT DO NOTHING",id,chat,matcher.group(1));
            // Old notification previews must not expose the replaced text. Do not send duplicate message notifications.
            update(c,"UPDATE notifications SET payload=jsonb_build_object('text',cast(? AS text)) WHERE message_id=?",NotificationRepository.preview(content),id);
            changed.add(id);
        }else{
            require(n.path("active").isBoolean(),"BAD_PAYLOAD");boolean active=n.path("active").asBoolean();
            if(op.equals("MESSAGE_REACTION")){
                String emoji=text(n,"emoji",8);require(Set.of("👍","❤️","😂","😮","😢","🎉").contains(emoji),"BAD_PAYLOAD");
                int affected=active?update(c,"INSERT INTO message_reactions(message_id,user_id,emoji) VALUES (?,?,?) ON CONFLICT DO NOTHING",id,me,emoji):update(c,"DELETE FROM message_reactions WHERE message_id=? AND user_id=? AND emoji=?",id,me,emoji);
                if(affected>0){update(c,"UPDATE messages SET revision=revision+1 WHERE id=?",id);changed.add(id);}
            }else{
                if("GROUP".equals(string(c,"SELECT type FROM chats WHERE id=?",chat)))require(!"MEMBER".equals(group(c,chat,me)),"FORBIDDEN");
                if(active){
                    long previous=scalar(c,"SELECT id FROM messages WHERE chat_id=? AND pinned_at IS NOT NULL AND deleted_at IS NULL",chat);
                    if(previous==id)return reply(ok());
                    if(previous>0){update(c,"UPDATE messages SET pinned_at=NULL,revision=revision+1 WHERE id=?",previous);changed.add(previous);}
                    update(c,"UPDATE messages SET pinned_at=now(),revision=revision+1 WHERE id=?",id);changed.add(id);
                }else if(update(c,"UPDATE messages SET pinned_at=NULL,revision=revision+1 WHERE id=? AND pinned_at IS NOT NULL",id)>0)changed.add(id);
            }
        }
        return enhancementEvents(c,changed);
    }
    /** Validates message request n for username and user ID me, then stores it on c and prepares deliveries. */
    private Result send(Connection c,long me,String username,JsonNode n) throws SQLException {
        fields(n,"chatId","clientMessageId","content","quotes","forwardId","attachmentId");
        long chat=number(n,"chatId"); canSend(c,chat,me);
        UUID uuid; try { uuid=UUID.fromString(text(n,"clientMessageId",36)); } catch(IllegalArgumentException ex) { throw new Rejected("BAD_PAYLOAD"); }
        String identity=OperationJournal.fingerprint(n);
        long prior=scalar(c,"SELECT id FROM messages WHERE sender_id=? AND client_message_id=?",me,uuid);
        if(prior>0){String savedIdentity=string(c,"SELECT request_identity FROM messages WHERE id=?",prior);
            if(savedIdentity!=null){require(identity.equals(savedIdentity),"CLIENT_ID_CONFLICT");
                require(scalar(c,"SELECT count(*) FROM messages WHERE id=? AND deleted_at IS NULL",prior)==1,"MESSAGE_DELETED");
                visibleChat(c,me,prior);return Result.replay(accepted(c,prior,uuid));}}
        String content; Long forward=n.has("forwardId")?number(n,"forwardId"):null;
        // Step 9: a FILE or VOICE message carries the id of a finished upload; a forward reuses the source's file.
        Long requested=n.has("attachmentId")?number(n,"attachmentId"):null, attachment=requested;
        String kind="TEXT";
        if(forward!=null) {
            require(!n.has("content") && requested==null,"BAD_PAYLOAD"); long source=visibleChat(c,me,forward); require(scalar(c,"SELECT count(*) FROM messages WHERE id=? AND kind IN ('TEXT','FILE','VOICE')",forward)==1,"FORBIDDEN");
            content=string(c,"SELECT content FROM messages WHERE id=?",forward);
            kind=string(c,"SELECT kind FROM messages WHERE id=?",forward);
            long shared=scalar(c,"SELECT coalesce(attachment_id,0) FROM messages WHERE id=?",forward);
            if(shared>0) { require(scalar(c,"SELECT count(*) FROM attachments WHERE id=? AND status='READY'",shared)==1,"FILE_NOT_READY"); attachment=shared; }
        } else if(requested!=null) {
            require(!n.has("content"),"BAD_PAYLOAD");
            var attached=FILES.forSend(c,me,requested); kind=attached.kind(); content=attached.content();
        } else content=text(n,"content",4096);
        require(content!=null && Frame.bytes(content).length<=4096,"BAD_PAYLOAD");
        List<Long> quotes=new ArrayList<>();
        if(n.has("quotes")) {
            var q=n.get("quotes"); require(q.isArray() && q.size()<=5,"BAD_PAYLOAD");
            for(var v:q) { require(v.isIntegralNumber() && v.canConvertToLong() && v.longValue()>0 && !quotes.contains(v.longValue()),"BAD_PAYLOAD");
                require(visibleChat(c,me,v.longValue())==chat,"FORBIDDEN"); quotes.add(v.longValue()); }
        }
        String fingerprint;
        // Text messages keep the Step 8 fingerprint; only requests with attachmentId add it.
        List<Object> request=requested==null?List.of(chat,content,quotes,forward==null?0L:forward):List.of(chat,content,quotes,0L,requested);
        try { fingerprint=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JsonCodec.encode(request))); }
        catch(java.security.GeneralSecurityException ex) { throw new IllegalStateException(ex); }
        long old=scalar(c,"SELECT id FROM messages WHERE sender_id=? AND client_message_id=?",me,uuid);
        if(old>0) {
            require(scalar(c,"SELECT count(*) FROM messages WHERE id=? AND deleted_at IS NULL",old)==1,"MESSAGE_DELETED");
            require(fingerprint.equals(string(c,"SELECT request_hash FROM messages WHERE id=?",old)),"CLIENT_ID_CONFLICT");
            visibleChat(c,me,old);
            return Result.replay(accepted(c,old,uuid));
        }
        long id=scalar(c,"INSERT INTO messages(chat_id,sender_id,kind,content,client_message_id,request_hash,attachment_id,request_identity) VALUES (?,?,?,?,?,?,?,?) RETURNING id",chat,me,kind,content,uuid,fingerprint,attachment,identity);
        if(attachment!=null) FILES.link(c,id,attachment);
        update(c,"UPDATE chat_settings SET archived=false WHERE chat_id=?",chat);
        for(int i=0;i<quotes.size();i++) update(c,"INSERT INTO message_quotes(message_id,position,quoted_message_id,quoted_excerpt) SELECT ?,?,?,left(content,500) FROM messages WHERE id=?",id,(short)i,quotes.get(i),quotes.get(i));
        if(forward!=null) update(c,"INSERT INTO message_forwards(message_id,original_message_id,original_sender_id,forwarded_by) SELECT ?,id,sender_id,? FROM messages WHERE id=?",id,me,forward);
        var matcher=MENTION.matcher("TEXT".equals(kind)?content:"");   // a file name is not a mention
        while(matcher.find()) update(c,"INSERT INTO message_mentions(message_id,user_id) SELECT ?,u.id FROM users u JOIN chat_members cm ON cm.user_id=u.id WHERE cm.chat_id=? AND u.username=? ON CONFLICT DO NOTHING",id,chat,matcher.group(1));
        update(c,"INSERT INTO message_receipts(message_id,user_id) SELECT ?,user_id FROM chat_members WHERE chat_id=? AND user_id<>?",id,chat,me);
        // Step 10: the notifications (a stored one for each mention) follow the members' settings and muting.
        ChatMessage saved=message(c,id);
        return new Result(accepted(c,id,uuid),saved,members(c,chat),null,List.of(),NOTIFY.forMessage(c,saved,me));
    }
    /** Lists recipient usernames for chat on connection c. */
    static List<String> members(Connection c,long chat) throws SQLException {
        List<String> recipients=new ArrayList<>();
        try(var p=query(c,"SELECT u.username FROM chat_members cm JOIN users u ON u.id=cm.user_id WHERE cm.chat_id=?",chat);var rs=p.executeQuery()) {while(rs.next()) recipients.add(rs.getString(1));}
        return List.copyOf(recipients);
    }
    /** Stores a group notice in chat on c and prepares the actor's text and extra updates for delivery. */
    private static Result groupNotice(Connection c,long chat,long actor,String text,List<String> extra) throws SQLException {
        long id=scalar(c,"INSERT INTO messages(chat_id,kind,content) VALUES (?,'SYSTEM',?) RETURNING id",chat,text);
        var recipients=members(c,chat); var eventRecipients=new LinkedHashSet<>(recipients); eventRecipients.addAll(extra);
        return new Result(ok(),message(c,id),recipients,JsonCodec.object("CHAT_CHANGED"),List.copyOf(eventRecipients))
                .with(NOTIFY.forGroup(c,chat,actor,text,eventRecipients));   // Step 10: GROUP_CHANGE
    }
    /** Summarizes delivery and read receipts for message id on connection c. */
    private static String receiptState(Connection c,long id) throws SQLException {
        try(var q=query(c,"SELECT count(*),count(delivered_at),count(read_at) FROM message_receipts WHERE message_id=?",id);var rs=q.executeQuery()) {
            rs.next(); long all=rs.getLong(1),delivered=rs.getLong(2),read=rs.getLong(3);
            if(all==0)return "Accepted";
            if(read==all)return "Read";
            if(read>0)return "Partially read";
            if(delivered==all)return "Delivered";
            if(delivered>0)return "Partially delivered";
            return "Awaiting delivery";
        }
    }
    private static final AttachmentRepository FILES=new AttachmentRepository();
    /** Enriches message with stored attachment and message details from c. */
    public static ChatMessage decorate(Connection c,ChatMessage message) throws SQLException {
        long id=message.messageId();
        if(ChatMessage.FILE.equals(message.kind()) || ChatMessage.VOICE.equals(message.kind())) message=message.withAttachment(FILES.describe(c,id));
        if(scalar(c,"SELECT count(*) FROM messages WHERE id=? AND client_message_id IS NOT NULL",id)==0) return message;
        var quotes=new ArrayList<String>();
        try(var q=query(c,"SELECT CASE WHEN u.username IS NULL THEN q.quoted_excerpt ELSE u.username || ' — ' || q.quoted_excerpt END FROM message_quotes q LEFT JOIN messages m ON m.id=q.quoted_message_id LEFT JOIN users u ON u.id=m.sender_id WHERE q.message_id=? ORDER BY q.position",id);var rs=q.executeQuery()) {while(rs.next()) quotes.add(Objects.toString(rs.getString(1),""));}
        var mentions=new ArrayList<String>();
        try(var q=query(c,"SELECT u.username FROM message_mentions mm JOIN users u ON u.id=mm.user_id WHERE mm.message_id=? ORDER BY u.username",id);var rs=q.executeQuery()) {while(rs.next()) mentions.add(rs.getString(1));}
        boolean forwarded=scalar(c,"SELECT count(*) FROM message_forwards WHERE message_id=?",id)>0;
        long revision;java.time.Instant edited;boolean pinned;
        try(var q=query(c,"SELECT revision,edited_at,pinned_at IS NOT NULL FROM messages WHERE id=?",id);var rs=q.executeQuery()){
            require(rs.next(),"NOT_FOUND");revision=rs.getLong(1);var at=rs.getObject(2,OffsetDateTime.class);edited=at==null?null:at.toInstant();pinned=rs.getBoolean(3);
        }
        var reactions=new LinkedHashMap<String,Long>();
        try(var q=query(c,"SELECT emoji,count(*) FROM message_reactions WHERE message_id=? GROUP BY emoji ORDER BY emoji",id);var rs=q.executeQuery()){while(rs.next())reactions.put(rs.getString(1),rs.getLong(2));}
        return message.withExtras(new ChatMessage.Extras(List.copyOf(quotes),forwarded,List.copyOf(mentions),receiptState(c,id),revision,edited,pinned,reactions));
    }
    /** Builds the acceptance reply linking the client UUID to stored message id on c. */
    private static ObjectNode accepted(Connection c,long id,UUID uuid) throws SQLException {
        ObjectNode n=JsonCodec.object("MESSAGE_ACCEPTED").put("clientMessageId",uuid.toString()); n.set("message",JsonCodec.tree(message(c,id))); return n;
    }
    /** Loads the stored message and conversation fields for id on connection c. */
    private static ChatMessage message(Connection c,long id) throws SQLException {
        try(var p=query(c,"""
            SELECT m.id,m.chat_id,c.type,u.username,case when c.private_low=m.sender_id then high.username else low.username end,
                   m.content,m.created_at,m.kind FROM messages m JOIN chats c ON c.id=m.chat_id LEFT JOIN users u ON u.id=m.sender_id
                   LEFT JOIN users low ON low.id=c.private_low LEFT JOIN users high ON high.id=c.private_high WHERE m.id=?""",id);var rs=p.executeQuery()) {
            require(rs.next(),"NOT_FOUND"); return decorate(c,new ChatMessage(rs.getLong(1),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6),rs.getObject(7,OffsetDateTime.class).toInstant(),rs.getString(8)));
        }
    }
}
