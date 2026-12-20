package labnet.db;

import java.sql.*;
import java.util.*;
import labnet.protocol.JsonCodec;
import static labnet.db.ConversationRepository.*;

/** Call state is committed before the media relay authorizes an endpoint. */
public final class CallRepository {
    public record Started(UUID id,List<String> participants,List<Directed> notifications,boolean replay) {}
    /** Starts a media call for actor in chat on connection c without a retry ID. */
    public Started start(Connection c,String actor,long chat,String media)throws SQLException{return start(c,actor,chat,media,null);}
    /** Checks chat access and creates the requested media call on c. An operation ID lets actor recover a prior
     * start. */
    public Started start(Connection c,String actor,long chat,String media,UUID operation)throws SQLException{
        long me=user(c,actor);
        if(operation!=null){require(scalar(c,"SELECT id FROM users WHERE id=? FOR UPDATE",me)==me,"FORBIDDEN");
            try(var q=query(c,"SELECT id,chat_id,media FROM calls WHERE initiator_id=? AND start_operation_id=?",me,operation);var rs=q.executeQuery()){
                if(rs.next()){require(rs.getLong(2)==chat&&rs.getString(3).equals(media),"CLIENT_ID_CONFLICT");return new Started(rs.getObject(1,UUID.class),List.of(),List.of(),true);}
            }}
        ConversationRepository.canSend(c,chat,me);
        require(Set.of("AUDIO","VIDEO").contains(media),"BAD_PAYLOAD");
        require(scalar(c,"SELECT count(*) FROM chats WHERE id=? AND system_key IS NULL",chat)==1,"FORBIDDEN");
        List<String> names=members(c,chat);require(names.size()>=2&&names.size()<=8,"CALL_SIZE");
        var eligible=new ArrayList<String>();
        try(var q=query(c,"SELECT u.username FROM chat_members cm JOIN users u ON u.id=cm.user_id WHERE cm.chat_id=? AND (u.id=? OR NOT EXISTS(SELECT 1 FROM user_profiles p WHERE p.user_id=u.id AND NOT p.allow_calls)) ORDER BY u.username",chat,me);var rs=q.executeQuery()){
            while(rs.next())eligible.add(rs.getString(1));
        }
        require(eligible.size()>=2,"PRIVACY_DENIED");names=List.copyOf(eligible);
        require(scalar(c,"SELECT count(*) FROM calls WHERE chat_id=? AND status IN ('RINGING','ACTIVE')",chat)==0,"CALL_BUSY");
        UUID id=UUID.randomUUID();update(c,"INSERT INTO calls(id,chat_id,initiator_id,media,start_operation_id) VALUES (?,?,?,?,?)",id,chat,me,media,operation);
        update(c,"""
            INSERT INTO call_participants(call_id,user_id,role,status,joined_at)
            SELECT ?,user_id,CASE WHEN user_id=? THEN 'INITIATOR' ELSE 'INVITEE' END,
              CASE WHEN user_id=? THEN 'JOINED' ELSE 'INVITED' END,CASE WHEN user_id=? THEN now() END
            FROM chat_members cm WHERE chat_id=? AND (user_id=? OR NOT EXISTS(SELECT 1 FROM user_profiles p WHERE p.user_id=cm.user_id AND NOT p.allow_calls))
            """,id,me,me,me,chat,me);
        return new Started(id,List.copyOf(names),new NotificationRepository().forCall(c,chat,me,actor,names),false);
    }
    /** Checks on c whether actor may repeat a leave or end request for call. */
    public boolean mayRepeat(Connection c,String actor,UUID call,boolean end)throws SQLException{
        long me=user(c,actor);return scalar(c,end?"SELECT count(*) FROM calls WHERE id=? AND initiator_id=? AND status NOT IN ('RINGING','ACTIVE')":"SELECT count(*) FROM call_participants p JOIN calls c ON c.id=p.call_id WHERE p.call_id=? AND p.user_id=? AND c.status NOT IN ('RINGING','ACTIVE')",call,me)==1;
    }
    /** Checks actor's chat permissions and updates participation in call on connection c. */
    public void join(Connection c,String actor,UUID call,long chat)throws SQLException {
        long me=user(c,actor);ConversationRepository.canSend(c,chat,me);require(allows(c,me,"allow_calls"),"PRIVACY_DENIED");
        require(update(c,"""
            UPDATE call_participants SET status='JOINED',joined_at=now()
            WHERE call_id=? AND user_id=? AND status='INVITED'
              AND EXISTS(SELECT 1 FROM calls WHERE id=? AND status IN ('RINGING','ACTIVE'))
            """,call,me,call)==1,"CALL_NOT_INVITED");
        update(c,"UPDATE calls SET status='ACTIVE',started_at=coalesce(started_at,now()) WHERE id=?",call);
    }
    /** Records actor's departure or declined invitation for call on connection c. */
    public void leave(Connection c,String actor,UUID call)throws SQLException {
        long me=user(c,actor);
        update(c,"""
            UPDATE call_participants SET status=CASE WHEN status='JOINED' THEN 'LEFT' ELSE 'DECLINED' END,
                left_at=CASE WHEN status='JOINED' THEN GREATEST(now(),joined_at) ELSE NULL END
            WHERE call_id=? AND user_id=? AND status IN ('JOINED','INVITED')
            """,call,me);
    }
    /** Marks unanswered invitations for call id as missed on connection c. */
    public void expireInvitations(Connection c,UUID id)throws SQLException {
        update(c,"UPDATE call_participants SET status='MISSED' WHERE call_id=? AND status='INVITED'",id);
    }
    /** Closes call id and resolves outstanding participant states on connection c. */
    public void end(Connection c,UUID id)throws SQLException {
        update(c,"UPDATE call_participants SET status='MISSED' WHERE call_id=? AND status='INVITED'",id);
        update(c,"UPDATE call_participants SET status='LEFT',left_at=GREATEST(now(),joined_at) WHERE call_id=? AND status='JOINED'",id);
        update(c,"UPDATE calls SET status=CASE WHEN started_at IS NULL THEN 'MISSED' ELSE 'ENDED' END,ended_at=GREATEST(now(),created_at) WHERE id=? AND status IN ('ACTIVE','RINGING')",id);
    }
    /** Reconciles unfinished calls and participants on connection c after a restart. */
    public void recover(Connection c)throws SQLException {
        update(c,"UPDATE call_participants SET status='MISSED' WHERE status='INVITED' AND call_id IN (SELECT id FROM calls WHERE status IN ('ACTIVE','RINGING'))");
        update(c,"UPDATE call_participants SET status='LEFT',left_at=GREATEST(now(),joined_at) WHERE status='JOINED' AND call_id IN (SELECT id FROM calls WHERE status IN ('ACTIVE','RINGING'))");
        update(c,"UPDATE calls SET status='FAILED',ended_at=GREATEST(now(),created_at) WHERE status IN ('ACTIVE','RINGING')");
    }
}
