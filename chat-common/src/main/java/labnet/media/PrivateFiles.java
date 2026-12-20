package labnet.media;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;
/** Private application-owned paths only. Never call for a shared/user-selected download directory. */
public final class PrivateFiles {
    /** Prevents construction of this filesystem utility. */
    private PrivateFiles(){}
    /** Creates dir and its parents as needed, then restricts access to the directory. */
    public static void directory(Path dir)throws IOException{
        Files.createDirectories(dir);protect(dir,true);
    }
    /** Applies private access permissions to the given file. */
    public static void file(Path file)throws IOException{protect(file,false);}
    /** Checks the path type against directory and applies owner permissions supported by the filesystem. */
    private static void protect(Path path,boolean directory)throws IOException{
        var attrs=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        if(attrs.isSymbolicLink()||attrs.isOther()||(directory?!attrs.isDirectory():!attrs.isRegularFile()))
            throw new IOException("Not a private regular path: "+path.getFileName());
        var posix=Files.getFileAttributeView(path,PosixFileAttributeView.class,LinkOption.NOFOLLOW_LINKS);
        if(posix!=null){posix.setPermissions(PosixFilePermissions.fromString(directory?"rwx------":"rw-------"));return;}
        var acl=Files.getFileAttributeView(path,AclFileAttributeView.class,LinkOption.NOFOLLOW_LINKS);
        if(acl==null)throw new IOException("Filesystem cannot enforce private access");
        var owner=acl.getOwner();
        var rule=AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class));
        if(directory)rule.setFlags(AclEntryFlag.DIRECTORY_INHERIT,AclEntryFlag.FILE_INHERIT);
        acl.setAcl(List.of(rule.build()));
        // Fail closed on broad, explicit allow entries. Inherited platform administrator/SYSTEM rights
        // may remain outside this ACL view; Windows effective-access review is still required.
        for(var entry:acl.getAcl())if(entry.type()==AclEntryType.ALLOW&&!entry.principal().equals(owner))
            throw new IOException("Private ACL still contains another allow principal: "+path.getFileName());
    }
}
