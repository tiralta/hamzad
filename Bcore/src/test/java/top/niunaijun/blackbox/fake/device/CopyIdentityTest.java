package top.niunaijun.blackbox.fake.device;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** 0.2.42: a restored copy keeps the ANDROID_ID it had (owner: apps asked to sign in again after a restore). */
public class CopyIdentityTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void blobRoundTrip() {
        byte[] b = CopyIdentity.encode("0123456789abcdef");
        assertEquals("0123456789abcdef", CopyIdentity.decode(b));
    }

    @Test public void badBlobsGiveNull() {
        assertNull(CopyIdentity.decode(null));
        assertNull(CopyIdentity.decode("android_id=0123456789abcdef\n".getBytes(StandardCharsets.US_ASCII)));
        assertNull(CopyIdentity.decode("hamzad-identity-v1\nandroid_id=xyz\n".getBytes(StandardCharsets.US_ASCII)));
        assertNull(CopyIdentity.decode("hamzad-identity-v1\nandroid_id=0123456789abcdef00\n".getBytes(StandardCharsets.US_ASCII)));
        assertNull(CopyIdentity.decode(new byte[5000]));
    }

    @Test public void upperCaseIdIsNormalised() {
        assertEquals("0123456789abcdef", CopyIdentity.decode("hamzad-identity-v1\nandroid_id=0123456789ABCDEF\n".getBytes(StandardCharsets.US_ASCII)));
    }

    @Test public void writeThenRead() throws IOException {
        File dir = new File(tmp.getRoot(), "keystore/2/com.example.app");
        assertNull(CopyIdentity.readFile(new File(dir, CopyIdentity.FILE)));
        CopyIdentity.writeFile(dir, "FEDCBA9876543210");
        assertEquals("fedcba9876543210", CopyIdentity.readFile(new File(dir, CopyIdentity.FILE)));
        assertFalse(new File(dir, CopyIdentity.FILE + ".tmp").exists());
    }

    @Test(expected = IOException.class) public void refusesBadId() throws IOException {
        CopyIdentity.writeFile(tmp.getRoot(), "not-an-id");
    }

    @Test public void corruptFileIsIgnored() throws IOException {
        File f = new File(tmp.getRoot(), CopyIdentity.FILE);
        Files.write(f.toPath(), "garbage".getBytes(StandardCharsets.US_ASCII));
        assertNull(CopyIdentity.readFile(f));
        assertTrue(CopyIdentity.isValid("0000000000000000"));
    }
}
