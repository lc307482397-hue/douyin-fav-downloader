package com.gege.douyinfav;

import android.app.Activity;
import android.os.Bundle;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 模块自带的说明页。真正的干活逻辑在 MainHook 里，注入到抖音进程运行。
 */
public class MainActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        TextView tv = new TextView(this);
        tv.setTextSize(16f);
        tv.setPadding(48, 48, 48, 48);
        tv.setLineSpacing(0f, 1.35f);
        String version = "";
        try {
            version = getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception ignored) {
        }
        tv.setText(
                "抖音收藏一键下载 v" + version + "\n\n"
                + "这是给已经 root、装了 LSPosed 的手机用的模块。它不用网页登录，"
                + "直接读抖音 App 已经加载出来的收藏视频，然后批量下载。\n\n"
                + "【安装步骤】\n"
                + "1. 安装这个 APK（就是你现在打开的这个）。\n"
                + "2. 打开 LSPosed，找到「抖音收藏一键下载」，打开启用开关。\n"
                + "3. 作用域只勾选「抖音」一个（com.ss.android.ugc.aweme），别勾别的。\n"
                + "4. 强行停止抖音（设置→应用→抖音→强行停止），再重新打开抖音。"
                + "光划掉后台不算强行停止。\n\n"
                + "【使用步骤】\n"
                + "1. 打开抖音，先点面板「清空」，再进「我 → 收藏」，停留在收藏标签页。\n"
                + "2. 这时屏幕右下角应该有一个小面板，点「开始收集」。\n"
                + "3. 慢慢往下刷收藏夹，面板上「下载(N)」的数字应该越刷越大。"
                + "刷到底、数字不再涨了，就点「停止收集」。\n"
                + "4. 先确认收集的是收藏、不是自己发的作品，再点下载。"
                + "下完去文件管理器的 Download/抖音收藏 文件夹里看，"
                + "能正常播放再继续。\n"
                + "5. 测试没问题，点「下载(N)」下载全部。100 多条建议连 WiFi、"
                + "插着电下，先预留几个 GB 空间。\n"
                + "6. 中途失败的不用怕，再点一次「下载」只会补下没下完的，"
                + "已经下好的会自动跳过。\n\n"
                + "【重要提醒】\n"
                + "· 你现在的抖音是 39.4.0，测试前先别升级抖音，保持这个版本，"
                + "免得变量太多不好排查。\n"
                + "· 收集到的下载地址会过期，收集完尽快下载，别攒几天再下。\n"
                + "· 下载下来的视频只供自己备份观看，别二次发布或商用。\n"
                + "· 如果面板没出现、数字不涨、或下载失败，截图发给我看："
                + "抖音收藏夹页面（带面板）、长按面板后 Download/抖音收藏/诊断.txt、"
                + "还有 LSPosed 里本模块的启用和作用域页面。\n"
        );

        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        setContentView(sv);
    }
}
