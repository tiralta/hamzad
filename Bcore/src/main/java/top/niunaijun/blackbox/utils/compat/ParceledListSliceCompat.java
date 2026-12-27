package top.niunaijun.blackbox.utils.compat;

import java.lang.reflect.Method;
import java.util.List;

import black.android.content.pm.BRParceledListSlice;

public class ParceledListSliceCompat {

	public static boolean isReturnParceledListSlice(Method method) {
		return method != null && method.getReturnType() == BRParceledListSlice.getRealClass();
	}

	public static boolean isParceledListSlice(Object obj) {
		return obj != null && obj.getClass() == BRParceledListSlice.getRealClass();
	}

	/**
	 * 0.2.24 (from NewBlackbox PR #66): on newer Android getInstalledPackages returns
	 * android.content.pm.PackageInfoList instead of ParceledListSlice. Builds that type around the
	 * copy's own list; null when the method returns something else or the type cannot be built.
	 */
	public static Object createPackageInfoList(List<?> list, Method method) {
		if (method == null || method.getReturnType() == null
				|| !"android.content.pm.PackageInfoList".equals(method.getReturnType().getName())) {
			return null;
		}
		try {
			return method.getReturnType().getConstructor(List.class).newInstance(list);
		} catch (Throwable t) {
			return null;
		}
	}

	public static Object create(List<?> list) {
		Object slice = BRParceledListSlice.get()._new(list);
		if (slice != null) {
			return slice;
		} else {
			slice = BRParceledListSlice.get()._new();
		}
		for (Object item : list) {
			BRParceledListSlice.get(slice).append(item);
		}
		BRParceledListSlice.get(slice).setLastSlice(true);
		return slice;
	}
}
