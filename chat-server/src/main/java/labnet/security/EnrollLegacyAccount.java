package labnet.security;
import labnet.Frame;
import labnet.db.*;
import java.util.Arrays;
/** Local DBA-only tool. Server must be stopped. No remote enrollment of a legacy name. */
public final class EnrollLegacyAccount {
    /** Reads the legacy username from args and prompts for the password used to enroll it. */
    public static void main(String[] args) throws Exception {
        if(args.length!=1||!Frame.validName(args[0])||args[0].equals("server"))throw new IllegalArgumentException("Usage: EnrollLegacyAccount username");
        var console=System.console();
        if(console==null)throw new IllegalStateException("Use a real terminal with masked password input");
        var config=DbConfig.fromEnvironment(DbConfig.SERVER).orElseThrow(()->new IllegalStateException("PMS_DB_URL is required"));
        char[] password=console.readPassword("New password for %s: ",args[0]);
        char[] confirmation=console.readPassword("Repeat password: ");
        try {
            if(!PasswordHasher.valid(password)||!Arrays.equals(password,confirmation))throw new IllegalArgumentException("Password policy or confirmation failed");
            String hash=PasswordHasher.hash(password);
            try(var db=new Database(config)) {
                db.migrate();
                if(!db.inTransaction(c->new AccountRepository().enrollLegacy(c,args[0],hash)))throw new IllegalStateException("No eligible legacy account; existing passwords are never overwritten");
            }
            console.printf("Legacy account enrolled. Existing user ID, profile and history preserved.%n");
        } finally { if(password!=null)Arrays.fill(password,'\0');if(confirmation!=null)Arrays.fill(confirmation,'\0'); }
    }
}
