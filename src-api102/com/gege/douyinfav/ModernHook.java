package com.gege.douyinfav;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Bundle;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedModule;

/**
 * Modern libxposed API 102 入口（v1.2-api102）。
 * 只负责注册 hook 并把生命周期事件转发给 FavCore，
 * 收集/下载/面板逻辑都在 FavCore 里，与经典 API 82 版共用。
 *
 * 入口注册见 META-INF/xposed/java_init.list，
 * 作用域见 META-INF/xposed/scope.list（只勾抖音），
 * API 版本要求见 META-INF/xposed/module.prop（min/target 均为 102）。
 * 需要支持 API 102 的新版 LSPosed/Vector，旧版（如 1.9.2）不会加载本版。
 */
public final class ModernHook extends XposedModule {

    private static final String TAG = "DouyinFav";
    private final AtomicBoolean hooksInstalled = new AtomicBoolean(false);
    private volatile String processName = "";

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        try {
            processName = param.getProcessName() == null
                    ? "" : param.getProcessName();
            FavCore.setLogger(new FavCore.Logger() {
                @Override
                public void log(String msg) {
                    ModernHook.this.log(Log.INFO, TAG, msg);
                }

                @Override
                public void log(String msg, Throwable t) {
                    ModernHook.this.log(Log.INFO, TAG, msg, t);
                }
            });
            FavCore.setProcessName(processName);
            FavCore.log("onModuleLoaded: processName=" + processName
                    + " framework=" + getFrameworkName()
                    + " " + getFrameworkVersion()
                    + " apiVersion=" + getApiVersion());
        } catch (Throwable t) {
            try {
                log(Log.ERROR, TAG, "[DouyinFav] onModuleLoaded error", t);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        try {
            String pkg = param.getPackageName();
            if (!FavCore.DOUYIN_PKG.equals(pkg)) return;
            // 与经典版一致：进程名以包名开头就 hook，
            // 面板只在有 Activity 时才挂，子进程没有 Activity 不受影响。
            if (!processName.startsWith(FavCore.DOUYIN_PKG)) {
                FavCore.log("onPackageReady: processName=" + processName
                        + " 不以包名开头，跳过");
                return;
            }
            if (!hooksInstalled.compareAndSet(false, true)) {
                FavCore.log("onPackageReady: hook 已注册过，跳过重复注册");
                return;
            }
            FavCore.log("onPackageReady: packageName=" + pkg
                    + " processName=" + processName + "，开始注册 hook");
            installHooks();
            FavCore.log("DouyinFav loaded in " + processName);
        } catch (Throwable t) {
            FavCore.noteError("onPackageReady", t);
        }
    }

    private void installHooks() {
        // 加载确认 Toast：Application.onCreate 先拿到 Context
        hookAfter("Application.onCreate",
                methodOf(Application.class, "onCreate"),
                new AfterHook() {
                    @Override
                    public void after(Object thisObject, Object[] args) {
                        FavCore.onApplicationCreate((Context) thisObject);
                    }
                });

        hookAfter("Activity.onCreate",
                methodOf(Activity.class, "onCreate", Bundle.class),
                new AfterHook() {
                    @Override
                    public void after(Object thisObject, Object[] args) {
                        FavCore.onActivityCreate((Activity) thisObject);
                    }
                });

        hookAfter("Activity.onResume",
                methodOf(Activity.class, "onResume"),
                new AfterHook() {
                    @Override
                    public void after(Object thisObject, Object[] args) {
                        FavCore.onActivityResume((Activity) thisObject);
                    }
                });

        hookAfter("Activity.onDestroy",
                methodOf(Activity.class, "onDestroy"),
                new AfterHook() {
                    @Override
                    public void after(Object thisObject, Object[] args) {
                        FavCore.onActivityDestroy((Activity) thisObject);
                    }
                });

        hookAfter("Activity.onWindowFocusChanged",
                methodOf(Activity.class, "onWindowFocusChanged", boolean.class),
                new AfterHook() {
                    @Override
                    public void after(Object thisObject, Object[] args) {
                        boolean hasFocus = args != null && args.length > 0
                                && Boolean.TRUE.equals(args[0]);
                        FavCore.onWindowFocusChanged(
                                (Activity) thisObject, hasFocus);
                    }
                });
    }

    private interface AfterHook {
        void after(Object thisObject, Object[] args);
    }

    private static Method methodOf(Class<?> cls, String name,
                                   Class<?>... params) {
        try {
            return cls.getDeclaredMethod(name, params);
        } catch (Throwable t) {
            FavCore.noteError("找不到方法 " + cls.getName() + "." + name, t);
            return null;
        }
    }

    /**
     * 注册一个 after 风格的 hook：先 chain.proceed() 跑原方法，
     * 再执行回调；回调异常全部吞掉并记录，绝不影响抖音本身。
     * 框架层再加一层 PROTECTIVE 兜底。
     */
    private void hookAfter(final String name, Method method,
                           final AfterHook after) {
        if (method == null) return;
        try {
            hook(method)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("gege_douyinfav_" + name)
                    .intercept(new Hooker() {
                        @Override
                        public Object intercept(Chain chain) throws Throwable {
                            Object result = chain.proceed();
                            try {
                                Object[] args = chain.getArgs() == null
                                        ? new Object[0]
                                        : chain.getArgs().toArray();
                                after.after(chain.getThisObject(), args);
                            } catch (Throwable t) {
                                FavCore.noteError("hook回调 " + name, t);
                            }
                            return result;
                        }
                    });
            FavCore.log("hook " + name + " 成功");
        } catch (Throwable t) {
            FavCore.noteError("hook " + name, t);
        }
    }
}
