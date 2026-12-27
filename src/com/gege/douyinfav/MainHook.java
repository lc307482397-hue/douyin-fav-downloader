package com.gege.douyinfav;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Bundle;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 经典 Xposed API 82 入口（v1.1 及以前的版本）。
 * 只负责注册 hook 并把生命周期事件转发给 FavCore，
 * 收集/下载/面板逻辑都在 FavCore 里，与 API 102 版共用。
 */
public class MainHook implements IXposedHookLoadPackage {

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            FavCore.setLogger(new FavCore.Logger() {
                @Override
                public void log(String msg) {
                    XposedBridge.log(msg);
                }

                @Override
                public void log(String msg, Throwable t) {
                    XposedBridge.log(msg + ": " + t);
                }
            });
            if (lpparam == null) {
                FavCore.log("handleLoadPackage: lpparam 为空，跳过");
                return;
            }
            if (!FavCore.DOUYIN_PKG.equals(lpparam.packageName)) return;
            // v1.1 放宽进程判断：包名对、进程名以包名开头就 hook。
            // 面板只在有 Activity 时才挂，子进程没有 Activity 不受影响。
            String proc = lpparam.processName == null ? "" : lpparam.processName;
            if (!proc.startsWith(FavCore.DOUYIN_PKG)) {
                FavCore.log("handleLoadPackage: processName=" + proc
                        + " 不以包名开头，跳过");
                return;
            }
            FavCore.setProcessName(proc);
            FavCore.log("handleLoadPackage: packageName=" + lpparam.packageName
                    + " processName=" + proc + "，开始注册 hook");

            // 加载确认 Toast：Application.onCreate 先拿到 Context
            try {
                XposedHelpers.findAndHookMethod(Application.class, "onCreate",
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(
                                    MethodHookParam param) {
                                FavCore.onApplicationCreate(
                                        (Context) param.thisObject);
                            }
                        });
                FavCore.log("hook Application.onCreate 成功");
            } catch (Throwable t) {
                FavCore.noteError("hook Application.onCreate", t);
            }

            try {
                XposedHelpers.findAndHookMethod(Activity.class, "onCreate",
                        Bundle.class, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(
                                    MethodHookParam param) {
                                FavCore.onActivityCreate(
                                        (Activity) param.thisObject);
                            }
                        });
                FavCore.log("hook Activity.onCreate 成功");
            } catch (Throwable t) {
                FavCore.noteError("hook Activity.onCreate", t);
            }

            try {
                XposedHelpers.findAndHookMethod(Activity.class, "onResume",
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(
                                    MethodHookParam param) {
                                FavCore.onActivityResume(
                                        (Activity) param.thisObject);
                            }
                        });
                FavCore.log("hook Activity.onResume 成功");
            } catch (Throwable t) {
                FavCore.noteError("hook Activity.onResume", t);
            }

            try {
                XposedHelpers.findAndHookMethod(Activity.class,
                        "onWindowFocusChanged", boolean.class,
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(
                                    MethodHookParam param) {
                                boolean hasFocus = param.args != null
                                        && param.args.length > 0
                                        && Boolean.TRUE.equals(param.args[0]);
                                FavCore.onWindowFocusChanged(
                                        (Activity) param.thisObject, hasFocus);
                            }
                        });
                FavCore.log("hook Activity.onWindowFocusChanged 成功");
            } catch (Throwable t) {
                FavCore.noteError("hook Activity.onWindowFocusChanged", t);
            }

            try {
                XposedHelpers.findAndHookMethod(Activity.class, "onDestroy",
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(
                                    MethodHookParam param) {
                                FavCore.onActivityDestroy(
                                        (Activity) param.thisObject);
                            }
                        });
                FavCore.log("hook Activity.onDestroy 成功");
            } catch (Throwable t) {
                FavCore.noteError("hook Activity.onDestroy", t);
            }

            FavCore.log("DouyinFav loaded in " + proc);
        } catch (Throwable t) {
            FavCore.noteError("handleLoadPackage", t);
        }
    }
}
