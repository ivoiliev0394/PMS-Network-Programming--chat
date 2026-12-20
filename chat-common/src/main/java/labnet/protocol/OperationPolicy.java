package labnet.protocol;
import java.util.Set;
/** Only durable mutations with bounded, owner-scoped replies get a generic idempotency receipt.
 * Media credentials and upload handles have a separate lifetime and must not be put into this table. */
public final class OperationPolicy {
    /** Prevents construction of this operation policy utility. */
    private OperationPolicy(){}
    private static final Set<String> MUTATIONS=Set.of("PROFILE_UPDATE","PROFILE_PHOTO_SET","GROUP_PHOTO_SET","PRIVACY_SET",
        "CONTACT_REQUEST","CONTACT_ACCEPT","CONTACT_DECLINE","CONTACT_REMOVE","BLOCK","UNBLOCK",
        "CATEGORY_CREATE","CATEGORY_RENAME","CATEGORY_DELETE","CATEGORY_MOVE","PRIVATE_OPEN","GROUP_CREATE","GROUP_DELETE",
        "GROUP_EDIT","GROUP_ADD","GROUP_REMOVE","GROUP_ROLE","GROUP_TRANSFER","GROUP_LEAVE","CHAT_CLEAR","MESSAGE_HIDE",
        "MESSAGE_DELETE","MESSAGE_EDIT","MESSAGE_REACTION","MESSAGE_PIN","SETTINGS_SET","NOTIFICATIONS_READ","CHAT_MUTE","CHAT_UNMUTE",
        "PRESENCE_SET","STATUS_SET","STATUS_CLEAR");
    /** Checks whether type is a mutation eligible for a durable retry receipt. */
    public static boolean durable(String type){return MUTATIONS.contains(type);}
    /** Checks whether type should produce a journal entry, including sends and message receipts. */
    public static boolean journals(String type){return durable(type)||"MESSAGE_SEND".equals(type)||"MESSAGE_ACK".equals(type);}
}
