package top.niunaijun.blackbox.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class IsolatedInstanceTest {
    @Test
    public void noInstanceKeepsTheServiceProcess() {
        assertEquals("com.android.chrome:sandboxed_process0", IsolatedInstance.processName("com.android.chrome",
                "com.android.chrome:sandboxed_process0", "org.chromium.content.app.SandboxedProcessService0", null));
        assertEquals("com.android.chrome:sandboxed_process0", IsolatedInstance.processName("com.android.chrome",
                "com.android.chrome:sandboxed_process0", "org.chromium.content.app.SandboxedProcessService0", ""));
        assertNull(IsolatedInstance.identifier(null));
    }

    @Test
    public void everyChromeRendererInstanceGetsItsOwnProcess() {
        String p0 = IsolatedInstance.processName("com.android.chrome", "com.android.chrome:sandboxed_process0",
                "org.chromium.content.app.SandboxedProcessService0", "0");
        String p1 = IsolatedInstance.processName("com.android.chrome", "com.android.chrome:sandboxed_process0",
                "org.chromium.content.app.SandboxedProcessService0", "1");
        assertEquals("com.android.chrome:sandboxed_process0:org.chromium.content.app.SandboxedProcessService0:0", p0);
        assertNotEquals(p0, p1);
        assertTrue(p1.contains(":sandboxed_process"));
        assertEquals("hz-instance:1", IsolatedInstance.identifier("1"));
    }

    @Test
    public void oddInstanceNamesStayDistinctAndSafe() {
        String a = IsolatedInstance.sanitize("a b");
        String b = IsolatedInstance.sanitize("a/b");
        assertNotEquals(a, b);
        assertTrue(a.matches("[A-Za-z0-9._-]+"));
        String longName = new String(new char[100]).replace('\0', 'x');
        assertTrue(IsolatedInstance.sanitize(longName).length() <= 49);
        assertEquals("pkg:pkg.Svc:3",
                IsolatedInstance.processName("pkg", null, ".Svc", "3"));
    }
}
