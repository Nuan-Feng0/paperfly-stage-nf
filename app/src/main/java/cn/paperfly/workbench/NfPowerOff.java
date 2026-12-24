package cn.paperfly.workbench;

import android.os.IBinder;
import android.system.Os;

import java.lang.reflect.Method;

/**
 * B 面板伪息屏：只关物理显示输出（SurfaceFlinger 层），不改 PowerManager 状态、不发 SCREEN_OFF。
 * app_process -Djava.class.path=<apk> /system/bin cn.paperfly.workbench.NfPowerOff 0   # 关面板
 * app_process -Djava.class.path=<apk> /system/bin cn.paperfly.workbench.NfPowerOff 2   # 恢复
 */
public final class NfPowerOff {
    private NfPowerOff() {}

    public static void main(String[] args) {
        int mode = args.length > 0 ? Integer.parseInt(args[0]) : 0;
        try {
            Class<?> clf = Class.forName("com.android.internal.os.ClassLoaderFactory");
            Method mk = clf.getDeclaredMethod("createClassLoader", String.class, String.class,
                    String.class, ClassLoader.class, int.class, boolean.class, String.class);
            String cp = Os.getenv("SYSTEMSERVERCLASSPATH");
            if (cp == null || cp.length() == 0) {
                cp = "/system/framework/services.jar:/system/framework/com.android.location.provider.jar";
            }
            ClassLoader cl = (ClassLoader) mk.invoke(null, cp, null, null,
                    ClassLoader.getSystemClassLoader(), 0, true, null);
            Class<?> dc = cl.loadClass("com.android.server.display.DisplayControl");
            Method load = Runtime.class.getDeclaredMethod("loadLibrary0", Class.class, String.class);
            load.setAccessible(true);
            load.invoke(Runtime.getRuntime(), dc, "android_servers");
            Method getIds = dc.getMethod("getPhysicalDisplayIds");
            Method getTok = dc.getMethod("getPhysicalDisplayToken", long.class);
            long[] ids = (long[]) getIds.invoke(null);
            Class<?> sc = Class.forName("android.view.SurfaceControl");
            Method setMode = sc.getMethod("setDisplayPowerMode", IBinder.class, int.class);
            if (ids != null) {
                for (long id : ids) {
                    IBinder tok = (IBinder) getTok.invoke(null, id);
                    setMode.invoke(null, tok, mode);
                    System.out.println("OK id=" + id + " mode=" + mode);
                }
            }
        } catch (Throwable t) {
            System.out.println("ERR " + t);
        }
        System.out.flush();
        Runtime.getRuntime().halt(0);
    }
}