package top.niunaijun.blackbox.utils;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class DeviceConfigAccessTest {

    @Test
    public void grantsOnlyReadDeviceConfigInsideACopyOnApi33And34() {
        assertTrue(DeviceConfigAccess.grantInCopy("android.permission.READ_DEVICE_CONFIG", 34, true));
        assertTrue(DeviceConfigAccess.grantInCopy("android.permission.READ_DEVICE_CONFIG", 33, true));
        assertFalse(DeviceConfigAccess.grantInCopy("android.permission.READ_DEVICE_CONFIG", 34, false));
        assertFalse(DeviceConfigAccess.grantInCopy("android.permission.READ_DEVICE_CONFIG", 32, true));
        assertFalse(DeviceConfigAccess.grantInCopy("android.permission.READ_DEVICE_CONFIG", 35, true));
        assertFalse(DeviceConfigAccess.grantInCopy("android.permission.WRITE_DEVICE_CONFIG", 34, true));
        assertFalse(DeviceConfigAccess.grantInCopy("android.permission.WRITE_SECURE_SETTINGS", 34, true));
        assertFalse(DeviceConfigAccess.grantInCopy(null, 34, true));
    }

    @Test
    public void configReadsAreRecognised() {
        assertTrue(DeviceConfigAccess.isConfigReadCall(new Object[]{null, "settings", "LIST_config", null, null}));
        assertTrue(DeviceConfigAccess.isConfigReadCall(new Object[]{"settings", "GET_config", "gservices/x", null}));
        assertFalse(DeviceConfigAccess.isConfigReadCall(new Object[]{null, "settings", "PUT_config", "a", null}));
        assertFalse(DeviceConfigAccess.isConfigReadCall(new Object[]{null, "settings", "GET_secure", "android_id", null}));
        assertFalse(DeviceConfigAccess.isConfigReadCall(new Object[]{null, "settings", "LIST_secure", null, null}));
        assertFalse(DeviceConfigAccess.isConfigReadCall(null));
    }

    @Test
    public void onlyARefusedConfigReadOnApi33And34IsAnsweredEmpty() {
        Object[] list = {null, "settings", "LIST_config", null, null};
        SecurityException refused = new SecurityException(
                "Permission denial: reading from settings requires:android.permission.READ_DEVICE_CONFIG");
        assertTrue(DeviceConfigAccess.answerRefusedReadAsEmpty(list, refused, 34));
        assertTrue(DeviceConfigAccess.answerRefusedReadAsEmpty(list, refused, 33));
        assertFalse(DeviceConfigAccess.answerRefusedReadAsEmpty(list, refused, 35));
        assertFalse(DeviceConfigAccess.answerRefusedReadAsEmpty(list, new IllegalStateException("dead"), 34));
        assertFalse(DeviceConfigAccess.answerRefusedReadAsEmpty(
                new Object[]{null, "settings", "PUT_config", "a", null}, refused, 34));
        assertFalse(DeviceConfigAccess.answerRefusedReadAsEmpty(
                new Object[]{null, "settings", "GET_secure", "android_id", null}, refused, 34));
    }
}
