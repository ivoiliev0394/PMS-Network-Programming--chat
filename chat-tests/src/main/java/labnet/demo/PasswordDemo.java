package labnet.demo;
import labnet.security.PasswordHasher;
public final class PasswordDemo {
    public static void main(String[] args) {
        char[] p = "long-example-password".toCharArray();
        String a=PasswordHasher.hash(p), b=PasswordHasher.hash(p);
        check(!a.equals(b)); check(PasswordHasher.verify(p,a)); check(PasswordHasher.verify(p,b));
        check(!PasswordHasher.verify("wrong-password-123".toCharArray(),a));
        check(!PasswordHasher.verify(p,null)); check(!PasswordHasher.verify(p,"broken"));
        check(!PasswordHasher.valid("short".toCharArray()));
        java.util.Arrays.fill(p,'\0');
        System.out.println("PASS password hashing (7 assertions)");
    }
    private static void check(boolean ok) { if (!ok) throw new AssertionError("password check"); }
}
