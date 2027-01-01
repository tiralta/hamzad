package top.niunaijun.blackbox.proxy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 0.2.49 audit (security): no engine proxy stub may be reachable by other apps. Every proxy
 * activity / service / provider / receiver in the Bcore manifest is exported="false", except
 * ProxyJobService, which stays exported but only with BIND_JOB_SERVICE (system only).
 */
public class ProxyExposureTest {
    private static String manifest() throws Exception {
        File f = new File("src/main/AndroidManifest.xml");
        if (!f.exists()) f = new File("Bcore/src/main/AndroidManifest.xml");
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static List<String> components(String xml) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("<(activity|service|provider|receiver)\\b[^>]*>", Pattern.DOTALL).matcher(xml);
        while (m.find()) out.add(m.group());
        return out;
    }

    @Test
    public void proxyStubsAreNotExported() throws Exception {
        int stubs = 0;
        for (String c : components(manifest())) {
            if (!c.contains(".proxy.")) continue;
            if (c.contains("ProxyVpnService")) continue;
            stubs++;
            if (c.contains("ProxyJobService")) {
                assertTrue("job stub must be system-only: " + c,
                        c.contains("android:permission=\"android.permission.BIND_JOB_SERVICE\""));
                continue;
            }
            assertTrue("proxy stub must say exported=false: " + c, c.contains("android:exported=\"false\""));
            assertFalse("proxy stub exported: " + c, c.contains("android:exported=\"true\""));
        }
        // 50 each of ProxyActivity, TransparentProxyActivity, ProxyPendingActivity, ProxyService,
        // ProxyContentProvider, ProxyJobService + the ProxyBroadcastReceiver
        assertEquals(301, stubs);
    }

    @Test
    public void engineBroadcastPermissionIsSignatureLevel() throws Exception {
        String xml = manifest();
        Matcher m = Pattern.compile("<permission\\b[^>]*ENGINE_BROADCAST[^>]*>", Pattern.DOTALL).matcher(xml);
        assertTrue("ENGINE_BROADCAST permission declared", m.find());
        assertTrue(m.group().contains("android:protectionLevel=\"signature\""));
        assertTrue(xml.contains("<uses-permission android:name=\"${applicationId}.permission.ENGINE_BROADCAST\""));
    }
}
