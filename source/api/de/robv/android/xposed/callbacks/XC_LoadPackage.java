package de.robv.android.xposed.callbacks;

/** 编译期桩，运行时由框架提供同名类。 */
public abstract class XC_LoadPackage {

    public XC_LoadPackage() {
    }

    public static final class LoadPackageParam {
        public String packageName;
        public ClassLoader classLoader;
        public String processName;
        public boolean isFirstApplication;
    }
}