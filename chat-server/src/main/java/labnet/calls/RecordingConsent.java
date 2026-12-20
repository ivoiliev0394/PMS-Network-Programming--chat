package labnet.calls;
import java.util.*;
/** All callers must vote yes for this specific roster and consent request. Caller serializes access. */
public final class RecordingConsent {
    private final UUID id=UUID.randomUUID();private final Set<String> roster;private final Set<String> yes=new HashSet<>();
    private final long deadline;private boolean cancelled;
    /** Snapshots the participant roster and sets a consent deadline relative to now. */
    public RecordingConsent(Set<String> roster,long now){if(roster.size()<2||roster.size()>8)throw new IllegalArgumentException("Recording needs 2..8 participants");this.roster=Set.copyOf(roster);deadline=now+30_000_000_000L;}
    /** Returns the unique ID of this consent request. */
    public UUID id(){return id;}
    /** Returns the participants whose consent is required. */
    public Set<String> roster(){return roster;}
    /** Records whether user allowed the matching request, checking membership and expiry at now. */
    public boolean vote(String user,UUID request,boolean allowed,long now){if(!id.equals(request)||!roster.contains(user)||cancelled||now>=deadline)return false;if(!allowed){cancelled=true;yes.clear();}else yes.add(user);return true;}
    /** Requires every roster member to agree while the request remains active. */
    public boolean approved(){return !cancelled&&yes.equals(roster);}
    /** Checks for cancellation or an unapproved request past its deadline at now. */
    public boolean expired(long now){return cancelled||(!approved()&&now>=deadline);}
    /** Invalidates the request and discards all positive votes. */
    public void cancel(){cancelled=true;yes.clear();}
}
