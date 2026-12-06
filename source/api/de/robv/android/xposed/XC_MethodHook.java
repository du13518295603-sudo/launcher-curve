package de.robv.android.xposed;

/** 编译期桩，运行时由框架提供同名类。方法描述符必须与真品一致。 */
public abstract class XC_MethodHook {

    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
    }

    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
    }

    public static class MethodHookParam {
        public Object[] args;
        public Object thisObject;
        public java.lang.reflect.Member method;

        public Object getResult() {
            return null;
        }

        public void setResult(Object result) {
        }

        public Throwable getThrowable() {
            return null;
        }

        public boolean hasThrowable() {
            return false;
        }
    }

    public static class Unhook {
        public void unhook() {
        }
    }
}