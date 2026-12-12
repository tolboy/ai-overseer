package dev.oseer.gate;

import dev.oseer.core.Platform;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;

/**
 * A gate killed mid-command (the dashboard's Stop ends a run with TerminateProcess on Windows)
 * runs no finally block, and the sources it held read-only stayed that way: the next writer
 * could not save them. The guard now lists each file before locking it, and the next gate,
 * the next run, or the dashboard after a Stop replays the list.
 */
public final class GateReadOnlyRecoveryTest implements Suite {
    @Override public String name() { return "gate-read-only-recovery"; }

    @Override public void run(Check check) throws Exception {
        Path root = Files.createTempDirectory("oseer-gate-ro-").toRealPath();
        check.eq("nothing to recover without a list", 0, GateRunner.recoverReadOnly(root));

        Path source = root.resolve("src/app.js");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "x", StandardCharsets.UTF_8);
        Path outside = root.getParent().resolve(root.getFileName() + "-outside.txt");
        Files.writeString(outside, "y", StandardCharsets.UTF_8);
        boolean dos = Platform.isWindows()
                || Files.getFileAttributeView(source, java.nio.file.attribute.PosixFileAttributeView.class) == null;
        String entry;
        String escape;
        if (dos) {
            Files.getFileAttributeView(source, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).setReadOnly(true);
            Files.getFileAttributeView(outside, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).setReadOnly(true);
            entry = "D\tsrc/app.js";
            escape = "D\t../" + outside.getFileName();
        } else {
            Files.setPosixFilePermissions(source, PosixFilePermissions.fromString("r--r--r--"));
            Files.setPosixFilePermissions(outside, PosixFilePermissions.fromString("r--r--r--"));
            entry = "P\trw-r--r--\tsrc/app.js";
            escape = "P\trw-r--r--\t../" + outside.getFileName();
        }
        check.that("the source starts read-only, as a killed gate left it", !Files.isWritable(source));

        Path marker = GateRunner.readOnlyMarker(root);
        Files.createDirectories(marker.getParent());
        Files.writeString(marker, entry + "\n" + escape + "\nD\tgone.js\nnot a line\n", StandardCharsets.UTF_8);
        check.eq("the listed file is restored", 1, GateRunner.recoverReadOnly(root));
        check.that("the source is writable again", Files.isWritable(source));
        check.that("the list is removed once replayed", !Files.exists(marker));
        check.that("an entry naming a path outside the checkout is ignored", !Files.isWritable(outside));
        check.eq("a second recovery finds nothing", 0, GateRunner.recoverReadOnly(root));

        if (dos) {
            Files.getFileAttributeView(outside, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).setReadOnly(false);
        } else {
            Files.setPosixFilePermissions(outside, PosixFilePermissions.fromString("rw-r--r--"));
        }
        Files.deleteIfExists(outside);
    }
}
