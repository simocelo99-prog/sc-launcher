import io.sigpipe.jbsdiff.Diff;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.MessageDigest;

/**
 * Delta patch generator for the release workflow (v1.3.5) — NOT part
 * of the app. Computes a bsdiff (jbsdiff, pure JVM) patch from the
 * previous release's TV APK to the new one, and prints the sizes and
 * SHA-256 hashes the workflow writes into SC-Launcher-TV-patch.json.
 *
 * Usage: PatchTool <oldApk> <newApk> <patchOut>
 * Prints: PATCH_SIZE, PATCH_SHA256, APK_SIZE, APK_SHA256 (one per line).
 *
 * Compiled and run in CI only (see .github/workflows/release.yml);
 * the TV app itself only ever APPLIES patches (UpdateChecker).
 */
public class PatchTool {

    private static String sha256(byte[] data) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder(hash.length * 2);
        for (byte b : hash) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            System.err.println("usage: PatchTool <oldApk> <newApk> <patchOut>");
            System.exit(2);
        }
        byte[] oldData = Files.readAllBytes(Paths.get(args[0]));
        byte[] newData = Files.readAllBytes(Paths.get(args[1]));
        ByteArrayOutputStream patchOut = new ByteArrayOutputStream();
        Diff.diff(oldData, newData, patchOut);
        byte[] patch = patchOut.toByteArray();
        Files.write(Paths.get(args[2]), patch);
        System.out.println("PATCH_SIZE=" + patch.length);
        System.out.println("PATCH_SHA256=" + sha256(patch));
        System.out.println("APK_SIZE=" + newData.length);
        System.out.println("APK_SHA256=" + sha256(newData));
    }
}
