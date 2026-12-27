package com.gege.douyinfav;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.DialogInterface;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;
import android.util.SparseArray;
import android.util.SparseLongArray;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.FileInputStream;
import java.io.RandomAccessFile;
import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;


/**
 * 抖音收藏一键下载核心逻辑（经典 API 82 版与 Modern API 102 版共用）。
 * 入口层（hook 注册）分别在 MainHook（经典版）和 ModernHook（API 102 版），
 * 本类不依赖任何 Xposed API，只接收入口层转发的生命周期事件。
 *
 * 原理（版本无关，不依赖抖音混淆类名）：
 * 用户在收藏夹里往下刷时，抖音自己已经把收藏视频的数据加载进内存，
 * 挂在列表 Adapter 的数据集合里。本模块只在用户点「开始收集」后，
 * 定时扫描当前页面 RecyclerView 的 Adapter 数据，递归反射对象图，
 * 提取 aweme id / 标题 / 视频播放地址。不伪造请求、不碰签名、
 * 不需要网页登录/Cookie。用户点「下载」后才联网下载。
 *
 * 所有 hook 与反射都 try/catch 包裹，绝不让抖音闪退。
 */
public final class FavCore {

    private FavCore() {
    }

    public static final String DOUYIN_PKG = "com.ss.android.ugc.aweme";
    private static final String PANEL_TAG = "gege_douyin_fav_panel";
    private static final String SAVE_DIR_NAME = "抖音收藏";
    private static final long SCAN_INTERVAL_MS = 700L; // v1.7 识别提速
    private static final int MAX_DEPTH = 8;
    // 每个顶层条目独立预算：单个条目的巨大对象图不能饿死后面的条目
    private static final int MAX_OBJECTS_PER_ITEM = 6000;
    private static final long ITEM_BUDGET_MS = 150L;
    // 一轮扫描的总时长上限（后台线程），到点就停，下一轮接着扫没扫过的
    private static final long ROUND_BUDGET_MS = 5000L; // v1.7 后台并行扫描
    private static final int MAX_ITEMS_PER_ROUND = 240;
    // 已扫条目隔这么久才允许重扫（更新会过期的地址），期间不挡新条目
    private static final long RESCAN_AFTER_MS = 90000L;
    // 顶层条目去重后上限（v1.5：v1.4 上轮条目 700 太多，优先可见来源）
    private static final int MAX_TOP_ITEMS = 800; // v1.7 每轮条目上限提高
    // Activity 字段集合无法判断属于哪个标签页（作品/收藏/喜欢…），
    // v1.5 默认停用该来源，防把自己作品列表从 ViewModel 扫进来。
    // 代码保留，改 true 可重新启用。
    private static final boolean ENABLE_ACTIVITY_FIELD_SOURCE = false;
    // v1.9 收集范围保险：用户收藏 100 多条，超过 300 自动停，防失控
    private static final int MAX_COLLECTED_DEFAULT = 300;
    private static final String UA_BROWSER =
            "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";
    private static final String UA_APP =
            "Mozilla/5.0 (Linux; Android 16; zh_CN) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36 "
                    + "com.ss.android.ugc.aweme/39.4.0";

    // ---------------- 状态 ----------------

    private static final ConcurrentHashMap<String, FavItem> ITEMS =
            new ConcurrentHashMap<String, FavItem>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile boolean collecting = false;
    // v1.9 离开收藏页自动暂停（收集开关保持开，面板显示已暂停）
    private static volatile boolean collectPausedNotFav = false;
    private static final AtomicInteger collectCap =
            new AtomicInteger(MAX_COLLECTED_DEFAULT);
    // v1.9 vid 双重去重：vid -> aweme id；已下载 vid 集合
    private static final ConcurrentHashMap<String, String> VID_INDEX =
            new ConcurrentHashMap<String, String>();
    private static final Set<String> DOWNLOADED_VIDS =
            Collections.newSetFromMap(
                    new ConcurrentHashMap<String, Boolean>());
    private static final Object STORE_LOCK = new Object();
    private static volatile boolean scanRunning = false;
    private static volatile String lastError = "";
    private static final AtomicInteger scanCount = new AtomicInteger(0);
    private static final AtomicInteger dlDone = new AtomicInteger(0);
    // v1.6：完成数里区分无水印 / 带水印兜底，不能假装去水印成功
    private static final AtomicInteger dlNoWatermark = new AtomicInteger(0);
    private static final AtomicInteger dlWatermark = new AtomicInteger(0);
    private static final AtomicInteger dlFail = new AtomicInteger(0);
    private static final AtomicInteger dlSkip = new AtomicInteger(0);
    // v1.6 去水印优先开关（默认开），选择对话框和下载全部共用，内存保存
    private static volatile boolean noWatermarkFirst = true;
    private static volatile String lastDownloadSummary = "";
    private static final AtomicInteger dlRemaining = new AtomicInteger(0);
    // 已扫描顶层条目的 identity -> 上次扫描时间（弱引用，不挡 GC）
    private static final Map<Object, Long> SCANNED_ITEMS =
            Collections.synchronizedMap(new WeakHashMap<Object, Long>());
    // 诊断计数（最近一轮 + 累计丢弃）
    private static final AtomicInteger diagRvCount = new AtomicInteger(0);
    private static final AtomicInteger diagCollCount = new AtomicInteger(0);
    private static final AtomicInteger diagTopItems = new AtomicInteger(0);
    private static final AtomicInteger diagNewScanned = new AtomicInteger(0);
    private static final AtomicInteger diagAdded = new AtomicInteger(0);
    private static final AtomicInteger diagDropNoId = new AtomicInteger(0);
    private static final AtomicInteger diagDropNoUrl = new AtomicInteger(0);
    private static final AtomicInteger diagHolderCount = new AtomicInteger(0);
    private static final AtomicInteger diagDirectItems = new AtomicInteger(0);
    private static final AtomicInteger diagLooseStored = new AtomicInteger(0);
    // v1.5 可见性过滤：最近一轮因离屏跳过的容器数
    private static final AtomicInteger diagOffscreenSkipped =
            new AtomicInteger(0);
    // 各容器累计贡献的新入库数（键=容器类名+Adapter类名，跨轮稳定）
    private static final ConcurrentHashMap<String, AtomicInteger>
            diagContainerAdded =
            new ConcurrentHashMap<String, AtomicInteger>();
    // 最近一轮的结构快照（RV/Adapter/集合/条目类名），写诊断文件用
    private static volatile String diagStructure = "（还没扫描过）";
    // 各来源累计贡献的新入库数（定位收藏网格页到底哪条路通）
    private static final AtomicInteger diagSrcAdapter = new AtomicInteger(0);
    private static final AtomicInteger diagSrcHolder = new AtomicInteger(0);
    private static final AtomicInteger diagSrcTag = new AtomicInteger(0);
    private static final AtomicInteger diagSrcListener = new AtomicInteger(0);
    private static final AtomicInteger diagSrcActivity = new AtomicInteger(0);
    private static final AtomicInteger diagSrcView = new AtomicInteger(0);
    // v1.9 范围控制诊断计数
    private static final AtomicInteger diagWhitelistSkipped =
            new AtomicInteger(0);
    private static final AtomicInteger diagPausedRounds =
            new AtomicInteger(0);
    private static final AtomicInteger diagFilterNonVideo =
            new AtomicInteger(0);
    private static final AtomicInteger diagFilterRelation =
            new AtomicInteger(0);
    private static final AtomicInteger diagDupVid = new AtomicInteger(0);
    private static final AtomicInteger diagCapRefused =
            new AtomicInteger(0);
    // v1.10 根条目诊断：白名单列表大小、根条目接受/拒绝及原因
    private static final AtomicInteger diagWhitelistListSize =
            new AtomicInteger(0);
    private static final AtomicInteger diagRootSeen = new AtomicInteger(0);
    private static final AtomicInteger diagRootAccepted =
            new AtomicInteger(0);
    private static final AtomicInteger diagRootRejectNoId =
            new AtomicInteger(0);
    private static final AtomicInteger diagRootRejectNonVideo =
            new AtomicInteger(0);
    private static final AtomicInteger diagRootRejectRelation =
            new AtomicInteger(0);
    private static final AtomicInteger diagRootRejectOther =
            new AtomicInteger(0);
    private static final AtomicInteger diagRelationFieldSkipped =
            new AtomicInteger(0);
    private static final AtomicInteger roundRootSeen = new AtomicInteger(0);
    private static final AtomicInteger roundRootAccepted =
            new AtomicInteger(0);
    private static final AtomicInteger roundRootRejected =
            new AtomicInteger(0);
    private static volatile String diagLastRoundRoot = "暂无";
    private static volatile String diagActivityClass = "";
    // v1.12 下载当前：最近一次识别结果/失败原因（诊断用）
    private static volatile String diagCurrentInfo = "暂无";
    private static final AtomicBoolean currentScanRunning =
            new AtomicBoolean(false);
    private static volatile String firstDlFailReason = "";
    private static volatile String lastResolveInfo = "";
    // v1.7 下载速度采样
    private static final AtomicLong dlBytes = new AtomicLong(0);
    private static final AtomicLong dlStartAt = new AtomicLong(0);
    private static final AtomicInteger dlTotalTargets = new AtomicInteger(0);
    private static final AtomicLong lastPanelSpeedAt = new AtomicLong(0);
    // v1.7 容器/Adapter 缓存：首轮普查确认后，后续轮次只扫已确认的
    // 可见容器，全视图树普查降为每 10 轮一次
    private static final List<WeakReference<View>> cachedContainers =
            Collections.synchronizedList(new ArrayList<WeakReference<View>>());
    private static final AtomicInteger scanRound = new AtomicInteger(0);
    // Adapter -> 已找到的数据集合（列表引用本身会随抖音更新内容，
    // 缓存引用即可，不必每轮在主线程深挖反射）
    private static final Map<Object, List<Object[]>> adapterListsCache =
            Collections.synchronizedMap(new WeakHashMap<Object, List<Object[]>>());
    // v1.8 收藏 Aweme 列表缓存：诊断确认 CollectAwemeAdapter 的
    // adapter.x 就是完整收藏列表（46 条 Aweme）。找到后缓存
    // Adapter+字段路径，后续轮次只扫这个列表和可见 ViewHolder，
    // 跳过其他 100+ 垃圾集合的深挖（普查轮除外）。
    private static volatile WeakReference<Object> cachedAwemeAdapterRef =
            new WeakReference<Object>(null);
    private static volatile WeakReference<Collection<?>> cachedAwemeListRef =
            new WeakReference<Collection<?>>(null);
    private static volatile WeakReference<View> cachedAwemeContainerRef =
            new WeakReference<View>(null);
    private static volatile String cachedAwemeContainerKey = "";
    private static volatile String cachedAwemeWhere = "";
    // 类 -> 字段+hint 缓存，对象图扫描免去反复枚举/读注解
    private static final ConcurrentHashMap<Class<?>, List<Object[]>>
            fieldCache = new ConcurrentHashMap<Class<?>, List<Object[]>>();

    private static WeakReference<Activity> currentActivityRef =
            new WeakReference<Activity>(null);
    private static WeakReference<Button> collectBtnRef =
            new WeakReference<Button>(null);
    private static WeakReference<Button> downloadBtnRef =
            new WeakReference<Button>(null);
    private static WeakReference<Button> selectBtnRef =
            new WeakReference<Button>(null);
    private static WeakReference<AlertDialog> selectDialogRef =
            new WeakReference<AlertDialog>(null);
    private static WeakReference<TextView> statusRef =
            new WeakReference<TextView>(null);
    private static WeakReference<View> panelRef =
            new WeakReference<View>(null);
    // v1.11 面板拖动/收起状态（进程内记住，强停重开恢复默认）
    private static WeakReference<View> panelHeaderRef =
            new WeakReference<View>(null);
    private static WeakReference<View> panelBodyRef =
            new WeakReference<View>(null);
    private static WeakReference<TextView> miniBtnRef =
            new WeakReference<TextView>(null);
    private static volatile boolean panelCollapsed = false;
    private static volatile int panelPosX = -1;
    private static volatile int panelPosY = -1;
    private static volatile boolean loadedToastShown = false;
    private static volatile String processName = "";

    private static final ExecutorService SCAN_EXEC =
            Executors.newSingleThreadExecutor();
    // v1.7 顶层条目对象图扫描 4 线程分片（与调度线程分开，防死锁）
    private static final ExecutorService ITEM_SCAN_EXEC =
            Executors.newFixedThreadPool(4);
    // v1.7 分片下载专用池
    private static final ExecutorService RANGE_EXEC =
            Executors.newFixedThreadPool(4);
    // v1.7 下载并发 2 -> 5
    private static final ExecutorService DOWNLOAD_EXEC =
            Executors.newFixedThreadPool(5);

    private static final Runnable COLLECT_RUNNABLE = new Runnable() {
        @Override
        public void run() {
            try {
                if (!collecting) return;
                scanOnce();
            } catch (Throwable t) {
                lastError = "收集调度: " + t;
                log("collect runnable error", t);
            } finally {
                if (collecting) {
                    MAIN.postDelayed(COLLECT_RUNNABLE, SCAN_INTERVAL_MS);
                }
            }
        }
    };

    // ---------------- 数据模型 ----------------

    /** 地址元数据：编码/码率/分辨率，排序和诊断用（v1.9）。 */
    static final class UrlMeta {
        String codec = "";      // H264 / HEVC / ""
        long bitrate = 0;       // bps，未知 0
        int width = 0;
        int height = 0;
        boolean audioOnly = false;

        UrlMeta copy() {
            UrlMeta m = new UrlMeta();
            m.codec = codec; m.bitrate = bitrate;
            m.width = width; m.height = height;
            m.audioOnly = audioOnly;
            return m;
        }

        void mergeFrom(UrlMeta o) {
            if (o == null) return;
            if (codec.isEmpty() && !o.codec.isEmpty()) codec = o.codec;
            if (bitrate <= 0) bitrate = o.bitrate;
            if (width <= 0) width = o.width;
            if (height <= 0) height = o.height;
            audioOnly = audioOnly || o.audioOnly;
        }

        int codecRank() {
            if ("H264".equals(codec)) return 0;
            if ("HEVC".equals(codec)) return 2;
            return 1;
        }

        long qualityScore() {
            long h = height > 0 ? Math.min(height, 1080) : 0;
            long br = bitrate > 0 ? Math.min(bitrate / 1000, 8000) : 0;
            return h * 10 + br;
        }

        String desc() {
            StringBuilder sb = new StringBuilder();
            sb.append(codec.isEmpty() ? "编码未知" : codec);
            if (height > 0) sb.append("/").append(height).append("p");
            if (bitrate > 0) {
                long tenths = Math.round(bitrate / 100000.0);
                sb.append("/").append(tenths / 10).append(".")
                        .append(tenths % 10).append("Mbps");
            }
            if (audioOnly) sb.append("/音频流");
            return sb.toString();
        }
    }

    static final class FavItem {
        final String id;
        volatile String title;
        volatile LinkedHashSet<String> urls;
        // v1.7 video vid（区别于 aweme id），构造无水印播放端点用
        volatile String vid;
        // v1.7 play_addr / download_addr 来源地址分开记优先级
        volatile LinkedHashSet<String> playUrls =
                new LinkedHashSet<String>();
        volatile LinkedHashSet<String> downloadUrls =
                new LinkedHashSet<String>();
        // v1.7 每条地址尝试记录（host/HTTP码/类型/最终采用），诊断用
        final StringBuilder attemptLog = new StringBuilder();
        volatile boolean done;
        volatile boolean failed;
        // v1.6 勾选状态：null=未手动选过（默认未下载全选、已下载不选）
        volatile Boolean selected;
        // 最终成功用的地址类型："无水印" / "带水印" / ""（还没下成）
        volatile String downloadedKind = "";
        // v1.9 地址元数据与最终采用地址的编码/校验结果
        volatile Map<String, UrlMeta> urlMeta =
                new HashMap<String, UrlMeta>();
        volatile String finalMetaDesc = "";
        final long collectedAt;

        FavItem(String id, String title, LinkedHashSet<String> urls) {
            this.id = id;
            this.title = title;
            this.urls = urls;
            this.collectedAt = System.currentTimeMillis();
        }
    }

    /** 一次对象图扫描中拼凑出的候选作品。 */
    static final class Candidate {
        String id;
        int idPriority = -1;
        String title;
        int titlePriority = -1;
        final LinkedHashSet<String> urls = new LinkedHashSet<String>();
        // 字段名含 download 的地址单独记，下载时排最前
        final LinkedHashSet<String> downloadUrls = new LinkedHashSet<String>();
        // v1.7 play_addr 来源地址（通常无水印）与 video vid
        final LinkedHashSet<String> playUrls = new LinkedHashSet<String>();
        String vid;
        int vidPriority = -1;
        // 字段名不可靠（混淆单字母）时的 18-20 位数字 id 候选及出现次数
        final Map<String, Integer> looseIds = new HashMap<String, Integer>();
        boolean hasCover = false;
        boolean looseUsed = false;
        // v1.9 非视频过滤证据
        boolean hasVideoObject = false;
        boolean hasPlayAddr = false;
        boolean durationKnown = false;
        long durationValue = -1L;
        boolean explicitNonVideo = false; // 明确类型证据(68图文/直播)
        boolean hasImages = false; // 弱证据,不单独过滤
        boolean trustedRoot = false; // v1.10 白名单列表根 Aweme
        String rejectReason = "";
        // v1.9 本候选（bit_rate 条目等）的编码/码率/分辨率，
        // 扫描集合元素时应用到该元素收集到的地址上
        String metaCodec = "";
        long metaBitrate = 0;
        int metaWidth = 0;
        int metaHeight = 0;
        final Map<String, UrlMeta> urlMeta =
                new HashMap<String, UrlMeta>();

        UrlMeta ownMeta() {
            UrlMeta m = new UrlMeta();
            m.codec = metaCodec;
            m.bitrate = metaBitrate;
            m.width = metaWidth;
            m.height = metaHeight;
            return m;
        }

        void applyOwnMetaToUrls() {
            UrlMeta own = ownMeta();
            if (own.codec.isEmpty() && own.bitrate <= 0
                    && own.width <= 0 && own.height <= 0) {
                return;
            }
            for (String u : urls) {
                UrlMeta m = urlMeta.get(u);
                if (m == null) {
                    urlMeta.put(u, own.copy());
                } else {
                    m.mergeFrom(own);
                }
            }
        }

        boolean valid() {
            ensureLooseId();
            return id != null && !urls.isEmpty();
        }

        /**
         * 可入库：有 id+地址，或只有可靠 id（字段名明确，优先级>=1）。
         * 收藏网格页模型可能只有 id/标题/封面、没有 play_addr，
         * id-only 也先收下，下载时再尝试补地址，不要把 id 丢掉。
         * v1.4 放宽：字段名全混淆时，18-20 位数字候选只要同条目内
         * 同时有标题/封面/视频地址作证据，也允许 id-only 入库。
         */
        boolean storable() {
            ensureLooseId();
            rejectReason = "";
            // v1.8 垃圾条目过滤：标题恰为「抖音」且无地址的是
            // 宽松 id 误收。v1.10 可信根条目有可靠 id 时不误杀。
            if (urls.isEmpty() && title != null
                    && "抖音".equals(title.trim())
                    && !(trustedRoot && idPriority >= 1)) {
                rejectReason = "other";
                return false;
            }
            // relation 标题是嵌套误入对象;根条目仅含 relation
            // 字段不拒绝(扫描时已整棵跳过该字段)。
            if (title != null) {
                String t = title.trim().toLowerCase();
                if (t.equals("relation") || t.equals("retain_analysis")) {
                    diagFilterRelation.incrementAndGet();
                    rejectReason = "relation";
                    return false;
                }
            }
            // v1.10 非视频只认明确类型证据(aweme_type=68 图文/
            // 直播)且无 play_addr;duration=0 单独不构成过滤理由
            // (收藏列表模型时长常为 0 占位,曾误杀整表只剩1条),
            // hasImages 弱证据也不过滤。
            if (explicitNonVideo && playUrls.isEmpty() && !hasPlayAddr) {
                diagFilterNonVideo.incrementAndGet();
                rejectReason = "nonVideo";
                return false;
            }
            if (id == null) {
                rejectReason = "noId";
                return false;
            }
            // v1.10 白名单根 Aweme 只要有 id 就入库,标题/地址后补
            if (trustedRoot) return true;
            boolean ok = !urls.isEmpty() || idPriority >= 1 || looseUsed;
            if (!ok) rejectReason = "other";
            return ok;
        }

        void noteLooseId(String v) {
            Integer n = looseIds.get(v);
            looseIds.put(v, Integer.valueOf(n == null ? 1 : n.intValue() + 1));
        }

        /**
         * 没有可靠 id 时，从数字候选里挑一个当 id：
         * 出现次数多优先，其次 19 位优先。必须有标题/封面/视频地址
         * 作证据才启用，防把用户 id、时间戳之类误收。
         */
        void ensureLooseId() {
            if (idPriority >= 1) return;
            if (looseIds.isEmpty()) return;
            // v1.8 证据收紧：标题须长度>2（「抖音」这类短标题不算
            // 证据），或有封面/视频地址，才允许宽松 id 入库
            boolean titleEvidence = title != null
                    && title.trim().length() > 2;
            if (!titleEvidence && !hasCover && urls.isEmpty()) return;
            String best = null;
            int bestCount = -1;
            int bestLenScore = -1;
            for (Map.Entry<String, Integer> e : looseIds.entrySet()) {
                int cnt = e.getValue().intValue();
                int lenScore = e.getKey().length() == 19 ? 1 : 0;
                if (cnt > bestCount
                        || (cnt == bestCount && lenScore > bestLenScore)) {
                    best = e.getKey();
                    bestCount = cnt;
                    bestLenScore = lenScore;
                }
            }
            if (best != null) {
                id = best;
                idPriority = 0;
                looseUsed = true;
            }
        }

        void setId(String v, int priority) {
            if (v != null && priority > idPriority) {
                id = v;
                idPriority = priority;
            }
        }

        void setVid(String v, int priority) {
            if (v != null && !v.isEmpty() && priority > vidPriority) {
                vid = v;
                vidPriority = priority;
            }
        }

        void setTitle(String v, int priority) {
            if (v == null) return;
            String t = v.trim();
            if (t.isEmpty()) return;
            if (priority > titlePriority
                    || (priority == titlePriority
                        && (title == null || t.length() > title.length()))) {
                title = t;
                titlePriority = priority;
            }
        }

        void mergeFrom(Candidate other) {
            if (other == null) return;
            setId(other.id, other.idPriority);
            setTitle(other.title, other.titlePriority);
            urls.addAll(other.urls);
            downloadUrls.addAll(other.downloadUrls);
            playUrls.addAll(other.playUrls);
            setVid(other.vid, other.vidPriority);
            hasCover = hasCover || other.hasCover;
            hasVideoObject = hasVideoObject || other.hasVideoObject;
            hasPlayAddr = hasPlayAddr || other.hasPlayAddr;
            if (other.durationKnown) {
                // 取最大值:嵌套对象里的 0 占位不能盖掉真实时长
                if (!durationKnown
                        || other.durationValue > durationValue) {
                    durationValue = other.durationValue;
                }
                durationKnown = true;
            }
            explicitNonVideo = explicitNonVideo || other.explicitNonVideo;
            hasImages = hasImages || other.hasImages;
            if (metaCodec.isEmpty()) metaCodec = other.metaCodec;
            if (metaBitrate <= 0) metaBitrate = other.metaBitrate;
            if (metaWidth <= 0) metaWidth = other.metaWidth;
            if (metaHeight <= 0) metaHeight = other.metaHeight;
            for (Map.Entry<String, UrlMeta> e
                    : other.urlMeta.entrySet()) {
                UrlMeta m = urlMeta.get(e.getKey());
                if (m == null) {
                    urlMeta.put(e.getKey(), e.getValue().copy());
                } else {
                    m.mergeFrom(e.getValue());
                }
            }
            for (Map.Entry<String, Integer> e : other.looseIds.entrySet()) {
                Integer n = looseIds.get(e.getKey());
                looseIds.put(e.getKey(), Integer.valueOf(
                        (n == null ? 0 : n.intValue())
                                + e.getValue().intValue()));
            }
        }
    }

    /** 单个顶层条目的扫描上下文：独立预算，互不饿死。 */
    static final class ScanCtx {
        final Set<Object> visited =
                Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        int objectCount = 0;
        int added = 0;      // 本条目扫描中新入库的作品数
        int stored = 0;     // 本条目扫描中入库（含更新）的作品数
        final long deadline = System.currentTimeMillis() + ITEM_BUDGET_MS;

        boolean exhausted() {
            if (objectCount > MAX_OBJECTS_PER_ITEM) return true;
            // 每 256 个对象才查一次时间，省开销
            if ((objectCount & 0xFF) == 0
                    && System.currentTimeMillis() > deadline) {
                return true;
            }
            return false;
        }
    }

    // ---------------- 入口层转发 ----------------

    /** 日志出口，由入口层注入（经典版与 API 102 版分别注入）。 */
    public interface Logger {
        void log(String msg);
        void log(String msg, Throwable t);
    }

    private static volatile Logger logger;

    public static void setLogger(Logger l) {
        logger = l;
    }

    public static void setProcessName(String proc) {
        processName = proc == null ? "" : proc;
    }

    public static void noteError(String where, Throwable t) {
        lastError = where + ": " + t;
        log(where + " error", t);
    }

    public static void onApplicationCreate(Context ctx) {
        try {
            maybeShowLoadedToast(ctx);
        } catch (Throwable t) {
            noteError("加载Toast(Application)", t);
        }
    }

    public static void onActivityCreate(final Activity a) {
        try {
            currentActivityRef = new WeakReference<Activity>(a);
            // onCreate 后延迟 800ms 重试挂载，等 decorView 就绪
            MAIN.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        installPanel(a);
                    } catch (Throwable t) {
                        noteError("装面板(onCreate延迟)", t);
                    }
                }
            }, 800L);
        } catch (Throwable t) {
            noteError("装面板(onCreate)", t);
        }
    }

    public static void onActivityResume(Activity a) {
        try {
            currentActivityRef = new WeakReference<Activity>(a);
            maybeShowLoadedToast(a);
            installPanel(a);
        } catch (Throwable t) {
            noteError("装面板(onResume)", t);
        }
    }

    public static void onWindowFocusChanged(Activity a, boolean hasFocus) {
        try {
            if (!hasFocus) return;
            currentActivityRef = new WeakReference<Activity>(a);
            installPanel(a);
        } catch (Throwable t) {
            noteError("装面板(onWindowFocusChanged)", t);
        }
    }

    /** Activity 销毁时安全关闭选择对话框，避免窗口泄漏/闪退。 */
    public static void onActivityDestroy(Activity a) {
        try {
            AlertDialog d = selectDialogRef.get();
            if (d != null && d.isShowing()) {
                d.dismiss();
            }
            selectDialogRef = new WeakReference<AlertDialog>(null);
        } catch (Throwable t) {
            log("onActivityDestroy 关对话框失败", t);
        }
    }

    private static void dismissSelectDialog() {
        try {
            AlertDialog d = selectDialogRef.get();
            if (d != null && d.isShowing()) d.dismiss();
        } catch (Throwable ignored) {
        }
        selectDialogRef = new WeakReference<AlertDialog>(null);
    }

    /**
     * 加载确认 Toast：每进程只弹一次，延迟约 1 秒。
     * 看到它 = 模块已注入抖音；看不到 = 模块没注入（先查 LSPosed 启用/作用域）。
     */
    private static void maybeShowLoadedToast(final Context ctx) {
        try {
            if (ctx == null || loadedToastShown) return;
            loadedToastShown = true;
            final Context appCtx = ctx.getApplicationContext() != null
                    ? ctx.getApplicationContext() : ctx;
            MAIN.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        Toast.makeText(appCtx, "收藏下载模块已加载",
                                Toast.LENGTH_LONG).show();
                        log("加载确认 Toast 已弹出，processName=" + processName);
                    } catch (Throwable t) {
                        lastError = "加载Toast弹出: " + t;
                        log("loaded toast show error", t);
                    }
                }
            }, 1000L);
        } catch (Throwable t) {
            lastError = "加载Toast: " + t;
            log("maybeShowLoadedToast error", t);
        }
    }

    // ---------------- 悬浮面板 ----------------

    private static int dp(Activity a, int v) {
        float d = a.getResources().getDisplayMetrics().density;
        return Math.round(v * d);
    }

    private static GradientDrawable roundedBg(int color, float radiusPx) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radiusPx);
        return g;
    }

    private static Button makeButton(Activity a, String text) {
        Button b = new Button(a);
        b.setText(text);
        b.setTextSize(12f);
        b.setTextColor(Color.WHITE);
        b.setAllCaps(false);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(a, 10), dp(a, 6), dp(a, 10), dp(a, 6));
        b.setBackground(roundedBg(0xDD3A3A3A, dp(a, 8)));
        // 两列等宽（weight=1），面板不横向撑太宽
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.topMargin = dp(a, 4);
        lp.leftMargin = dp(a, 2);
        lp.rightMargin = dp(a, 2);
        b.setLayoutParams(lp);
        return b;
    }

    private static void installPanel(final Activity a) {
        try {
            if (a == null) {
                lastError = "装面板失败: Activity 为空";
                log("installPanel 失败: Activity 为空");
                return;
            }
            if (a.isFinishing()) {
                log("installPanel 跳过: Activity 正在关闭 "
                        + a.getClass().getName());
                return;
            }
            View decor = a.getWindow().getDecorView();
            if (!(decor instanceof ViewGroup)) {
                lastError = "装面板失败: decorView 不是 ViewGroup";
                log("installPanel 失败: decorView 不是 ViewGroup, decor="
                        + decor);
                return;
            }
            ViewGroup root = (ViewGroup) decor;
            View existing = root.findViewWithTag(PANEL_TAG);
            if (existing != null) {
                // 已有面板且就在当前 decorView 里：提到最前即可
                try {
                    existing.bringToFront();
                    existing.setElevation(100f);
                } catch (Throwable ignored) {
                }
                panelRef = new WeakReference<View>(existing);
                log("installPanel: 面板已存在于当前页面 "
                        + a.getClass().getName() + "，已 bringToFront");
                updatePanel();
                return;
            }
            // 已有面板但不在当前 decorView 里（挂在别的页面上）：摘掉重新挂
            View oldPanel = panelRef.get();
            if (oldPanel != null) {
                try {
                    ViewGroup oldParent = (ViewGroup) oldPanel.getParent();
                    if (oldParent != null) {
                        oldParent.removeView(oldPanel);
                        log("installPanel: 旧面板不在当前页面，已摘下重新挂");
                    }
                } catch (Throwable t) {
                    log("installPanel: 摘旧面板失败，继续新建", t);
                }
                panelRef = new WeakReference<View>(null);
            }

            final LinearLayout panel = new LinearLayout(a);
            panel.setTag(PANEL_TAG);
            panel.setOrientation(LinearLayout.VERTICAL);
            panel.setPadding(dp(a, 8), dp(a, 6), dp(a, 8), dp(a, 8));
            panel.setBackground(roundedBg(0xEE1E1E1E, dp(a, 10)));

            // v1.11 顶部拖动把手：标题行可拖，右侧「—」收起
            LinearLayout header = new LinearLayout(a);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            TextView dragTitle = new TextView(a);
            dragTitle.setText("≡ 收藏下载（按住拖动）");
            dragTitle.setTextColor(Color.WHITE);
            dragTitle.setTextSize(12f);
            dragTitle.setPadding(dp(a, 4), dp(a, 6), dp(a, 4), dp(a, 6));
            dragTitle.setBackground(roundedBg(0x553A3A3A, dp(a, 6)));
            LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            dragTitle.setLayoutParams(titleLp);
            Button collapseBtn = new Button(a);
            collapseBtn.setText("—");
            collapseBtn.setTextSize(14f);
            collapseBtn.setTextColor(Color.WHITE);
            collapseBtn.setAllCaps(false);
            collapseBtn.setMinWidth(0);
            collapseBtn.setMinimumWidth(0);
            collapseBtn.setMinHeight(0);
            collapseBtn.setMinimumHeight(0);
            collapseBtn.setPadding(dp(a, 12), dp(a, 4), dp(a, 12), dp(a, 4));
            collapseBtn.setBackground(roundedBg(0xDD3A3A3A, dp(a, 8)));
            LinearLayout.LayoutParams collapseLp =
                    new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
            collapseLp.leftMargin = dp(a, 6);
            collapseBtn.setLayoutParams(collapseLp);
            header.addView(dragTitle);
            header.addView(collapseBtn);
            panel.addView(header);

            LinearLayout body = new LinearLayout(a);
            body.setOrientation(LinearLayout.VERTICAL);
            panel.addView(body);

            TextView status = new TextView(a);
            status.setTextColor(0xFFFFD54F);
            status.setTextSize(11f);
            status.setText("收藏下载");
            body.addView(status);

            // v1.12 面板两列三行：开始/停止收集|下载当前，
            // 选择下载|下载全部(N)，清空独占一行
            Button collectBtn = makeButton(a, "开始收集");
            Button currentBtn = makeButton(a, "下载当前");
            Button selectBtn = makeButton(a, "选择下载");
            Button downloadBtn = makeButton(a, "下载全部(0)");
            Button clearBtn = makeButton(a, "清空");
            LinearLayout row1 = new LinearLayout(a);
            row1.setOrientation(LinearLayout.HORIZONTAL);
            row1.addView(collectBtn);
            row1.addView(currentBtn);
            LinearLayout row2 = new LinearLayout(a);
            row2.setOrientation(LinearLayout.HORIZONTAL);
            row2.addView(selectBtn);
            row2.addView(downloadBtn);
            LinearLayout row3 = new LinearLayout(a);
            row3.setOrientation(LinearLayout.HORIZONTAL);
            row3.addView(clearBtn);
            body.addView(row1);
            body.addView(row2);
            body.addView(row3);

            // v1.11 收起后的小按钮（显示已收集数，可拖，点击展开）
            final TextView miniBtn = new TextView(a);
            miniBtn.setText("藏0");
            miniBtn.setTextColor(Color.WHITE);
            miniBtn.setTextSize(13f);
            miniBtn.setGravity(Gravity.CENTER);
            miniBtn.setPadding(dp(a, 12), dp(a, 10), dp(a, 12), dp(a, 10));
            GradientDrawable miniBg = new GradientDrawable();
            miniBg.setColor(0xEE1E1E1E);
            miniBg.setCornerRadius(dp(a, 24));
            miniBg.setStroke(dp(a, 1), 0xFFFFD54F);
            miniBtn.setBackground(miniBg);
            miniBtn.setVisibility(View.GONE);
            panel.addView(miniBtn);
            collapseBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    try {
                        setPanelCollapsed(panel, true);
                    } catch (Throwable t) {
                        log("collapsePanel error", t);
                    }
                }
            });
            attachDrag(panel, dragTitle, false);
            attachDrag(panel, miniBtn, true);

            collectBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    try {
                        toggleCollect();
                    } catch (Throwable t) {
                        lastError = "切换收集: " + t;
                        log("toggleCollect error", t);
                    }
                }
            });
            currentBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    try {
                        downloadCurrent();
                    } catch (Throwable t) {
                        lastError = "下载当前: " + t;
                        log("downloadCurrent error", t);
                    }
                }
            });
            selectBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    try {
                        showSelectDialog(a);
                    } catch (Throwable t) {
                        lastError = "打开选择下载: " + t;
                        log("showSelectDialog error", t);
                    }
                }
            });
            downloadBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    try {
                        startDownloads(false);
                    } catch (Throwable t) {
                        lastError = "启动下载: " + t;
                        log("startDownloads error", t);
                    }
                }
            });
            // 长按面板（或按钮）= 只弹诊断，不触发下载
            // （以前长按还下第一条，诊断 Toast 会被下载结束 Toast 覆盖）
            View.OnLongClickListener longClick = new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    try {
                        toastDiagnostics();
                    } catch (Throwable t) {
                        lastError = "长按诊断: " + t;
                        log("longClick error", t);
                    }
                    return true;
                }
            };
            clearBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    try {
                        clearCollected();
                    } catch (Throwable t) {
                        lastError = "清空: " + t;
                        log("clearCollected error", t);
                    }
                }
            });
            panel.setOnLongClickListener(longClick);
            collectBtn.setOnLongClickListener(longClick);
            currentBtn.setOnLongClickListener(longClick);
            selectBtn.setOnLongClickListener(longClick);
            downloadBtn.setOnLongClickListener(longClick);
            clearBtn.setOnLongClickListener(longClick);

            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            // v1.11 用左上角坐标定位，方便拖动；首次挂载量出尺寸后
            // 放到旧默认位置（右下、离底 200dp），之后保持用户拖的位置
            lp.gravity = Gravity.TOP | Gravity.START;
            if (panelPosX >= 0 && panelPosY >= 0) {
                lp.leftMargin = panelPosX;
                lp.topMargin = panelPosY;
            }
            root.addView(panel, lp);
            final ViewGroup rootRef = root;
            panel.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (panelPosX < 0 || panelPosY < 0) {
                            panelPosX = rootRef.getWidth()
                                    - panel.getWidth() - dp(a, 10);
                            panelPosY = rootRef.getHeight()
                                    - panel.getHeight() - dp(a, 200);
                        }
                        clampPanelPosition(panel);
                    } catch (Throwable t) {
                        log("panel initial position error", t);
                    }
                }
            });
            // 窗口尺寸变化（旋转等）时把面板夹回可见区
            root.addOnLayoutChangeListener(
                    new View.OnLayoutChangeListener() {
                        @Override
                        public void onLayoutChange(View v, int l, int t,
                                int r, int b, int ol, int ot, int orr,
                                int ob) {
                            try {
                                if ((r - l) != (orr - ol)
                                        || (b - t) != (ob - ot)) {
                                    clampPanelPosition(panel);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            try {
                panel.bringToFront();
                panel.setElevation(100f);
            } catch (Throwable ignored) {
            }

            panelRef = new WeakReference<View>(panel);
            panelHeaderRef = new WeakReference<View>(header);
            panelBodyRef = new WeakReference<View>(body);
            miniBtnRef = new WeakReference<TextView>(miniBtn);
            applyPanelCollapsed(panel);
            collectBtnRef = new WeakReference<Button>(collectBtn);
            selectBtnRef = new WeakReference<Button>(selectBtn);
            downloadBtnRef = new WeakReference<Button>(downloadBtn);
            statusRef = new WeakReference<TextView>(status);
            log("installPanel 成功: 面板已挂到 " + a.getClass().getName()
                    + "，processName=" + processName);
            updatePanel();
        } catch (Throwable t) {
            lastError = "装面板失败: " + t;
            log("installPanel 失败", t);
        }
    }

    /** v1.11 收起/展开面板，状态进程内记住。 */
    private static void setPanelCollapsed(final View panel,
            boolean collapsed) {
        panelCollapsed = collapsed;
        applyPanelCollapsed(panel);
        // 尺寸变了，等布局完把位置夹回屏幕内
        panel.post(new Runnable() {
            @Override
            public void run() {
                try {
                    clampPanelPosition(panel);
                } catch (Throwable ignored) {
                }
            }
        });
        updatePanel();
    }

    private static void applyPanelCollapsed(View panel) {
        try {
            View header = panelHeaderRef.get();
            View body = panelBodyRef.get();
            TextView mini = miniBtnRef.get();
            if (header != null) {
                header.setVisibility(panelCollapsed
                        ? View.GONE : View.VISIBLE);
            }
            if (body != null) {
                body.setVisibility(panelCollapsed
                        ? View.GONE : View.VISIBLE);
            }
            if (mini != null) {
                mini.setVisibility(panelCollapsed
                        ? View.VISIBLE : View.GONE);
                mini.setText("藏" + ITEMS.size());
            }
            if (panel instanceof LinearLayout) {
                Activity a = currentActivityRef.get();
                int pad = a != null ? dp(a, panelCollapsed ? 2 : 8) : 8;
                int padTop = a != null
                        ? dp(a, panelCollapsed ? 2 : 6) : 6;
                panel.setPadding(pad, padTop, pad, pad);
                panel.setBackground(roundedBg(0xEE1E1E1E,
                        a != null ? dp(a, panelCollapsed ? 24 : 10) : 24));
            }
        } catch (Throwable t) {
            log("applyPanelCollapsed error", t);
        }
    }

    /** v1.11 把面板位置夹在父容器（屏幕）内，并记下位置。 */
    private static void clampPanelPosition(View panel) {
        try {
            View parent = (View) panel.getParent();
            if (parent == null || panel.getWidth() <= 0) return;
            int maxX = Math.max(0, parent.getWidth() - panel.getWidth());
            int maxY = Math.max(0, parent.getHeight() - panel.getHeight());
            int x = panelPosX < 0 ? maxX : panelPosX;
            int y = panelPosY < 0 ? maxY : panelPosY;
            x = Math.max(0, Math.min(x, maxX));
            y = Math.max(0, Math.min(y, maxY));
            panelPosX = x;
            panelPosY = y;
            ViewGroup.LayoutParams raw = panel.getLayoutParams();
            if (raw instanceof FrameLayout.LayoutParams) {
                FrameLayout.LayoutParams lp =
                        (FrameLayout.LayoutParams) raw;
                lp.gravity = Gravity.TOP | Gravity.START;
                lp.leftMargin = x;
                lp.topMargin = y;
                lp.rightMargin = 0;
                lp.bottomMargin = 0;
                panel.setLayoutParams(lp);
            }
        } catch (Throwable t) {
            log("clampPanelPosition error", t);
        }
    }

    /**
     * v1.11 给把手/小按钮装拖动：按住拖动整个面板，松手停住。
     * tapToExpand=true（小按钮）时，几乎没移动的点按视为点击展开，
     * 拖动则不展开。把手区域之外的按钮点击不受影响。
     */
    private static void attachDrag(final View panel, View handle,
            final boolean tapToExpand) {
        try {
            handle.setOnTouchListener(new View.OnTouchListener() {
                private float downRawX;
                private float downRawY;
                private int startX;
                private int startY;
                private boolean moved;

                @Override
                public boolean onTouch(View v, MotionEvent e) {
                    try {
                        switch (e.getActionMasked()) {
                            case MotionEvent.ACTION_DOWN:
                                downRawX = e.getRawX();
                                downRawY = e.getRawY();
                                startX = panelPosX;
                                startY = panelPosY;
                                moved = false;
                                return true;
                            case MotionEvent.ACTION_MOVE: {
                                float dx = e.getRawX() - downRawX;
                                float dy = e.getRawY() - downRawY;
                                if (Math.abs(dx) > 8 || Math.abs(dy) > 8) {
                                    moved = true;
                                }
                                if (moved) {
                                    panelPosX = startX + Math.round(dx);
                                    panelPosY = startY + Math.round(dy);
                                    clampPanelPosition(panel);
                                }
                                return true;
                            }
                            case MotionEvent.ACTION_UP:
                            case MotionEvent.ACTION_CANCEL:
                                if (tapToExpand && !moved
                                        && e.getActionMasked()
                                        == MotionEvent.ACTION_UP) {
                                    setPanelCollapsed(panel, false);
                                }
                                clampPanelPosition(panel);
                                return true;
                            default:
                                return true;
                        }
                    } catch (Throwable t) {
                        log("panel drag error", t);
                        return true;
                    }
                }
            });
        } catch (Throwable t) {
            log("attachDrag error", t);
        }
    }

    /** 下载速度估算：本批已下载字节 / 已用时间。 */
    private static String speedText() {
        long start = dlStartAt.get();
        if (start <= 0) return "";
        long elapsed = System.currentTimeMillis() - start;
        if (elapsed < 500) return "";
        double mbps = dlBytes.get() / 1048576.0 / (elapsed / 1000.0);
        long tenths = Math.round(mbps * 10);
        return (tenths / 10) + "." + (tenths % 10) + "MB/s";
    }

    private static void maybeUpdatePanelSpeed() {
        long now = System.currentTimeMillis();
        long last = lastPanelSpeedAt.get();
        if (now - last >= 1000
                && lastPanelSpeedAt.compareAndSet(last, now)) {
            updatePanel();
        }
    }

    private static void updatePanel() {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    TextView mini = miniBtnRef.get();
                    if (mini != null) {
                        mini.setText("藏" + ITEMS.size());
                    }
                    Button cb = collectBtnRef.get();
                    if (cb != null) {
                        cb.setText(collecting ? "停止收集" : "开始收集");
                    }
                    Button db = downloadBtnRef.get();
                    if (db != null) {
                        db.setText("下载全部(" + ITEMS.size() + ")");
                    }
                    TextView st = statusRef.get();
                    if (st != null) {
                        if (dlRemaining.get() > 0) {
                            int finished = dlDone.get() + dlFail.get()
                                    + dlSkip.get();
                            st.setText("下载中 " + finished + "/"
                                    + dlTotalTargets.get()
                                    + " 完成" + dlDone.get()
                                    + " 失败" + dlFail.get()
                                    + " 跳过" + dlSkip.get()
                                    + " " + speedText());
                        } else if (collecting && collectPausedNotFav) {
                            st.setText("已暂停：不在收藏页 已收集"
                                    + ITEMS.size() + "条" + idOnlySuffix());
                        } else if (collecting) {
                            st.setText("收集中…已收集" + ITEMS.size() + "条"
                                    + idOnlySuffix());
                        } else if (!lastError.isEmpty()) {
                            String e = lastError;
                            if (e.length() > 42) e = e.substring(0, 42) + "…";
                            st.setText("已收集" + ITEMS.size() + "条"
                                    + idOnlySuffix() + "\n" + e);
                        } else {
                            st.setText("已收集" + ITEMS.size() + "条"
                                    + idOnlySuffix());
                        }
                    }
                } catch (Throwable t) {
                    log("updatePanel error", t);
                }
            }
        });
    }

    /**
     * 清空已收集和已扫记录。首页推荐的完整模型很容易被误收集，
     * 进收藏夹前先清空，避免首页视频污染收藏数据。
     */
    private static void clearCollected() {
        int n = ITEMS.size();
        ITEMS.clear();
        VID_INDEX.clear();
        DOWNLOADED_VIDS.clear();
        collectCap.set(MAX_COLLECTED_DEFAULT);
        collectPausedNotFav = false;
        diagWhitelistSkipped.set(0);
        diagPausedRounds.set(0);
        diagFilterNonVideo.set(0);
        diagFilterRelation.set(0);
        diagDupVid.set(0);
        diagCapRefused.set(0);
        diagWhitelistListSize.set(0);
        diagRootSeen.set(0);
        diagRootAccepted.set(0);
        diagRootRejectNoId.set(0);
        diagRootRejectNonVideo.set(0);
        diagRootRejectRelation.set(0);
        diagRootRejectOther.set(0);
        diagRelationFieldSkipped.set(0);
        diagLastRoundRoot = "暂无";
        synchronized (SCANNED_ITEMS) {
            SCANNED_ITEMS.clear();
        }
        diagDropNoId.set(0);
        diagDropNoUrl.set(0);
        diagLooseStored.set(0);
        diagSrcAdapter.set(0);
        diagSrcHolder.set(0);
        diagSrcTag.set(0);
        diagSrcListener.set(0);
        diagSrcActivity.set(0);
        diagSrcView.set(0);
        diagOffscreenSkipped.set(0);
        diagContainerAdded.clear();
        cachedContainers.clear();
        synchronized (adapterListsCache) { adapterListsCache.clear(); }
        cachedAwemeAdapterRef = new WeakReference<Object>(null);
        cachedAwemeListRef = new WeakReference<Collection<?>>(null);
        cachedAwemeContainerRef = new WeakReference<View>(null);
        cachedAwemeContainerKey = "";
        cachedAwemeWhere = "";
        scanRound.set(0);
        lastError = "";
        toast("已清空 " + n + " 条。进收藏夹后再点开始收集");
        log("clearCollected: 清空" + n + "条");
        updatePanel();
    }

    // ---------------- v1.6 选择下载 ----------------

    private static List<FavItem> sortedItems() {
        List<FavItem> all = new ArrayList<FavItem>(ITEMS.values());
        Collections.sort(all, new Comparator<FavItem>() {
            @Override
            public int compare(FavItem a, FavItem b) {
                return Long.compare(a.collectedAt, b.collectedAt);
            }
        });
        return all;
    }

    /** 勾选状态：手动选过按手动的；没选过默认未下载全选、已下载不选。 */
    private static boolean isSelected(FavItem item) {
        Boolean s = item.selected;
        if (s != null) return s.booleanValue();
        return !item.done;
    }

    private static int selectedPendingCount(List<FavItem> items) {
        int n = 0;
        for (FavItem it : items) {
            if (isSelected(it) && !it.done) n++;
        }
        return n;
    }

    private static String itemLabel(int index, FavItem item) {
        String title = item.title == null ? "" : item.title.trim();
        StringBuilder sb = new StringBuilder();
        sb.append(index + 1).append(". ");
        sb.append(title.isEmpty() ? item.id : title);
        synchronized (item) {
            if (item.urls.isEmpty()) sb.append("  [待补地址]");
        }
        if (item.done) {
            sb.append("  [已下载");
            if (!item.downloadedKind.isEmpty()) {
                sb.append("·").append(item.downloadedKind);
            }
            sb.append("]");
        } else if (item.failed) {
            sb.append("  [上次失败]");
        }
        return sb.toString();
    }

    /**
     * 选择下载对话框：勾选要下的条目 + 去水印优先开关。
     * 全部用代码建 View，不依赖宿主资源；勾选状态存在条目上，
     * 关掉重开保持。Activity 销毁时由 onActivityDestroy 安全关闭。
     */
    private static void showSelectDialog(final Activity a) {
        try {
            if (a == null || a.isFinishing()
                    || (Build.VERSION.SDK_INT >= 17 && a.isDestroyed())) {
                toast("页面不在了，回到抖音收藏页再点选择下载");
                return;
            }
            final List<FavItem> items = sortedItems();
            if (items.isEmpty()) {
                toast("还没有收集到视频。先点「开始收集」，进收藏夹往下刷，"
                        + "等数字涨起来再选择下载");
                return;
            }
            dismissSelectDialog();

            LinearLayout root = new LinearLayout(a);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding(dp(a, 16), dp(a, 10), dp(a, 16), dp(a, 4));

            final Switch wmSwitch = new Switch(a);
            wmSwitch.setText("去水印优先（先试无水印地址，下不了再兜底带水印）");
            wmSwitch.setTextSize(13f);
            wmSwitch.setTextColor(0xFF222222);
            wmSwitch.setChecked(noWatermarkFirst);
            wmSwitch.setOnCheckedChangeListener(
                    new CompoundButton.OnCheckedChangeListener() {
                        @Override
                        public void onCheckedChanged(CompoundButton v,
                                                     boolean checked) {
                            noWatermarkFirst = checked;
                            log("去水印优先开关: " + (checked ? "开" : "关"));
                        }
                    });
            root.addView(wmSwitch);

            final TextView summary = new TextView(a);
            summary.setTextSize(12f);
            summary.setTextColor(0xFF666666);
            summary.setPadding(0, dp(a, 6), 0, dp(a, 2));
            root.addView(summary);

            final ListView listView = new ListView(a);
            LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(a, 380));
            listView.setLayoutParams(listLp);
            root.addView(listView);

            // 更新汇总和「下载选中(N)」按钮文字（对话框显示后才有按钮）
            final AlertDialog[] dialogHolder = new AlertDialog[1];
            final BaseAdapter[] adapterHolder = new BaseAdapter[1];
            final Runnable updateSummary = new Runnable() {
                @Override
                public void run() {
                    try {
                        int sel = 0;
                        for (FavItem it : items) {
                            if (isSelected(it)) sel++;
                        }
                        int pending = selectedPendingCount(items);
                        summary.setText("共 " + items.size() + " 条，已勾选 "
                                + sel + " 条，其中 " + pending
                                + " 条还没下载。点一行勾选/取消");
                        AlertDialog d = dialogHolder[0];
                        if (d != null) {
                            Button pos = d.getButton(
                                    DialogInterface.BUTTON_POSITIVE);
                            if (pos != null) {
                                pos.setText("下载选中(" + pending + ")");
                            }
                        }
                        if (adapterHolder[0] != null) {
                            adapterHolder[0].notifyDataSetChanged();
                        }
                    } catch (Throwable t) {
                        log("updateSummary error", t);
                    }
                }
            };

            BaseAdapter adapter = new BaseAdapter() {
                @Override
                public int getCount() {
                    return items.size();
                }

                @Override
                public Object getItem(int position) {
                    return items.get(position);
                }

                @Override
                public long getItemId(int position) {
                    return position;
                }

                @Override
                public View getView(final int position, View convertView,
                                    ViewGroup parent) {
                    try {
                        LinearLayout row;
                        CheckBox check;
                        TextView label;
                        if (convertView instanceof LinearLayout
                                && convertView.getTag() instanceof Object[]) {
                            row = (LinearLayout) convertView;
                            Object[] holder = (Object[]) row.getTag();
                            check = (CheckBox) holder[0];
                            label = (TextView) holder[1];
                        } else {
                            row = new LinearLayout(a);
                            row.setOrientation(LinearLayout.HORIZONTAL);
                            row.setGravity(Gravity.CENTER_VERTICAL);
                            row.setPadding(dp(a, 2), dp(a, 8),
                                    dp(a, 2), dp(a, 8));
                            check = new CheckBox(a);
                            check.setFocusable(false);
                            label = new TextView(a);
                            label.setTextSize(13f);
                            label.setTextColor(0xFF222222);
                            label.setMaxLines(2);
                            LinearLayout.LayoutParams labelLp =
                                    new LinearLayout.LayoutParams(
                                            0, ViewGroup.LayoutParams
                                                    .WRAP_CONTENT, 1f);
                            labelLp.leftMargin = dp(a, 6);
                            label.setLayoutParams(labelLp);
                            row.addView(check);
                            row.addView(label);
                            row.setTag(new Object[]{check, label});
                        }
                        final FavItem item = items.get(position);
                        check.setChecked(isSelected(item));
                        label.setText(itemLabel(position, item));
                        View.OnClickListener toggle =
                                new View.OnClickListener() {
                                    @Override
                                    public void onClick(View v) {
                                        try {
                                            item.selected = Boolean.valueOf(
                                                    !isSelected(item));
                                            updateSummary.run();
                                        } catch (Throwable t) {
                                            log("勾选切换 error", t);
                                        }
                                    }
                                };
                        row.setOnClickListener(toggle);
                        check.setOnClickListener(toggle);
                        return row;
                    } catch (Throwable t) {
                        log("选择列表 getView error", t);
                        TextView tv = new TextView(a);
                        tv.setText(itemLabel(position, items.get(position)));
                        return tv;
                    }
                }
            };
            adapterHolder[0] = adapter;
            listView.setAdapter(adapter);

            // 全选 / 全不选 / 反选
            LinearLayout btnRow = new LinearLayout(a);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            String[] names = new String[]{"全选", "全不选", "反选"};
            for (int i = 0; i < names.length; i++) {
                final int mode = i;
                Button b = new Button(a);
                b.setText(names[i]);
                b.setTextSize(12f);
                b.setAllCaps(false);
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                blp.leftMargin = dp(a, 2);
                blp.rightMargin = dp(a, 2);
                b.setLayoutParams(blp);
                b.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        try {
                            for (FavItem it : items) {
                                if (mode == 0) {
                                    it.selected = Boolean.TRUE;
                                } else if (mode == 1) {
                                    it.selected = Boolean.FALSE;
                                } else {
                                    it.selected = Boolean.valueOf(
                                            !isSelected(it));
                                }
                            }
                            updateSummary.run();
                        } catch (Throwable t) {
                            log("全选/反选 error", t);
                        }
                    }
                });
                btnRow.addView(b);
            }
            root.addView(btnRow);

            AlertDialog dialog = new AlertDialog.Builder(a)
                    .setTitle("选择要下载的收藏（共" + items.size() + "条）")
                    .setView(root)
                    .setPositiveButton("下载选中", null)
                    .setNegativeButton("取消", null)
                    .create();
            dialogHolder[0] = dialog;
            dialog.setOnDismissListener(
                    new DialogInterface.OnDismissListener() {
                        @Override
                        public void onDismiss(DialogInterface d) {
                            if (selectDialogRef.get() == d) {
                                selectDialogRef =
                                        new WeakReference<AlertDialog>(null);
                            }
                        }
                    });
            dialog.show();
            selectDialogRef = new WeakReference<AlertDialog>(dialog);
            // 覆盖确定按钮：没勾选时不关对话框，只提示
            Button pos = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
            if (pos != null) {
                pos.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        try {
                            List<FavItem> targets =
                                    new ArrayList<FavItem>();
                            for (FavItem it : items) {
                                if (isSelected(it) && !it.done) {
                                    targets.add(it);
                                }
                            }
                            if (targets.isEmpty()) {
                                toast("还没勾选要下载的，或者勾的都已经下载完了");
                                return;
                            }
                            if (dlRemaining.get() > 0) {
                                toast("正在下载中，等这一批下完再点");
                                return;
                            }
                            dismissSelectDialog();
                            startDownloadTargets(targets, "选中");
                        } catch (Throwable t) {
                            lastError = "下载选中: " + t;
                            log("download selected error", t);
                        }
                    }
                });
            }
            updateSummary.run();
            log("选择下载对话框已打开，共" + items.size() + "条，待下载选中"
                    + selectedPendingCount(items) + "条，去水印优先="
                    + noWatermarkFirst);
        } catch (Throwable t) {
            lastError = "打开选择下载: " + t;
            log("showSelectDialog error", t);
            toast("选择下载打开失败，长按面板看诊断");
        }
    }

    private static void toggleCollect() {
        collecting = !collecting;
        if (collecting) {
            collectPausedNotFav = false;
            // v1.9 数量保险触发后手动再点开始 = 确认继续，
            // 上限再放宽 300 条，避免立刻又被保险停掉
            if (ITEMS.size() >= collectCap.get()) {
                collectCap.set(ITEMS.size() + MAX_COLLECTED_DEFAULT);
                toast("已确认继续收集，上限放宽到 " + collectCap.get()
                        + " 条。只在收藏页收集，刷完先停止再离开");
            }
            toast("开始收集：确认停留在收藏标签页，再慢慢往下刷；离屏的作品页不会收，误收了点清空");
            MAIN.removeCallbacks(COLLECT_RUNNABLE);
            MAIN.post(COLLECT_RUNNABLE);
        } else {
            MAIN.removeCallbacks(COLLECT_RUNNABLE);
            toast("停止收集，已收集 " + ITEMS.size()
                    + " 条。地址会过期，尽快下载");
        }
        updatePanel();
    }

    private static int idOnlyCount() {
        int n = 0;
        for (FavItem it : ITEMS.values()) {
            synchronized (it) {
                if (it.urls.isEmpty()) n++;
            }
        }
        return n;
    }

    private static String idOnlySuffix() {
        int n = idOnlyCount();
        return n > 0 ? "（" + n + "条待补地址）" : "";
    }

    private static String diagnosticsText() {
        int idOnly = idOnlyCount();
        return "已收集" + ITEMS.size() + "条（有地址"
                + (ITEMS.size() - idOnly) + "，无地址" + idOnly
                + "）上轮条目" + diagTopItems.get()
                + " 新增" + diagAdded.get()
                + "，扫描" + scanCount.get() + "轮"
                + "\n上轮：容器" + diagRvCount.get()
                + " 集合" + diagCollCount.get()
                + " 新扫" + diagNewScanned.get()
                + " ViewHolder" + diagHolderCount.get()
                + " 兜底条目" + diagDirectItems.get()
                + " 离屏跳过容器" + diagOffscreenSkipped.get()
                + "\n丢弃无id " + diagDropNoId.get()
                + "，无地址入库 " + diagDropNoUrl.get()
                + "，宽松id入库 " + diagLooseStored.get()
                + "\n来源入库：Adapter " + diagSrcAdapter.get()
                + " ViewHolder " + diagSrcHolder.get()
                + " tag " + diagSrcTag.get()
                + " 监听 " + diagSrcListener.get()
                + " Activity字段 " + diagSrcActivity.get()
                + (ENABLE_ACTIVITY_FIELD_SOURCE ? "" : "(已停用)")
                + " View字段 " + diagSrcView.get()
                + "\nv1.10范围：白名单跳过容器" + diagWhitelistSkipped.get()
                + " 白名单列表大小" + diagWhitelistListSize.get()
                + " 暂停轮次" + diagPausedRounds.get()
                + (collectPausedNotFav ? "(当前已暂停:不在收藏页)" : "")
                + " 过滤非视频(明确类型)" + diagFilterNonVideo.get()
                + " relation标题拒绝" + diagFilterRelation.get()
                + " 嵌套relation字段跳过" + diagRelationFieldSkipped.get()
                + " vid重复合并" + diagDupVid.get()
                + " 上限拒绝" + diagCapRefused.get()
                + " 上限" + collectCap.get()
                + "\n根条目：累计看" + diagRootSeen.get()
                + " 接受" + diagRootAccepted.get()
                + " 拒绝[无id" + diagRootRejectNoId.get()
                + " 非视频" + diagRootRejectNonVideo.get()
                + " relation" + diagRootRejectRelation.get()
                + " 其他" + diagRootRejectOther.get() + "]"
                + " 上轮[" + diagLastRoundRoot + "]"
                + "\n下载当前：" + diagCurrentInfo
                + "\n去水印优先：" + (noWatermarkFirst ? "开" : "关")
                + (lastDownloadSummary.isEmpty() ? ""
                        : "\n上次下载：" + lastDownloadSummary)
                + (lastResolveInfo.isEmpty() ? ""
                        : "\n补地址：" + lastResolveInfo)
                + (lastError.isEmpty() ? "" : "\n最近错误：" + lastError);
    }

    private static void toastDiagnostics() {
        String msg = "诊断：" + diagnosticsText()
                + "\n完整诊断已写到 Download/" + SAVE_DIR_NAME + "/诊断.txt";
        toast(msg);
        log(msg.replace("\n", " | "));
        writeDiagnosticsFile();
    }

    /** 诊断文件里的条目明细：勾选、是否下载、最终水印类型。不含地址。 */
    private static String itemsDetailText() {
        StringBuilder sb = new StringBuilder();
        List<FavItem> items = sortedItems();
        if (items.isEmpty()) return "（无）\n";
        for (int i = 0; i < items.size(); i++) {
            FavItem it = items.get(i);
            int urlCount;
            int playCount;
            int dlCount;
            synchronized (it) {
                urlCount = it.urls.size();
                playCount = it.playUrls.size();
                dlCount = it.downloadUrls.size();
            }
            int unknownCount = 0;
            int playwmCount = 0;
            synchronized (it) {
                for (String u : it.urls) {
                    if (u.contains("playwm")) playwmCount++;
                    if (!it.playUrls.contains(u)
                            && !it.downloadUrls.contains(u)) {
                        unknownCount++;
                    }
                }
            }
            sb.append(i + 1).append(". id=").append(it.id)
                    .append(" vid=").append(it.vid == null ? "无" : "有")
                    .append(" 勾选=").append(isSelected(it) ? "是" : "否")
                    .append(" 地址数=").append(urlCount)
                    .append(" 地址分类[play_addr(无水印候选)=").append(playCount)
                    .append(" download_addr(带水印)=").append(dlCount)
                    .append(" 未知来源(按带水印计)=").append(unknownCount)
                    .append(" playwm=").append(playwmCount).append("]")
                    .append(" 状态=").append(it.done ? "已下载"
                            : (it.failed ? "失败" : "未下载"));
            if (!it.downloadedKind.isEmpty()) {
                sb.append(" 最终采用分类=").append(it.downloadedKind);
            }
            if (!it.finalMetaDesc.isEmpty()) {
                sb.append(" 最终地址=").append(it.finalMetaDesc);
            }
            if (it.title != null && !it.title.trim().isEmpty()) {
                String t = it.title.trim().replace("\n", " ");
                if (t.length() > 60) t = t.substring(0, 60) + "…";
                sb.append(" 标题=").append(t);
            }
            sb.append("\n");
            synchronized (it.attemptLog) {
                if (it.attemptLog.length() > 0) {
                    sb.append("   下载尝试:\n").append(it.attemptLog);
                }
            }
        }
        return sb.toString();
    }

    /**
     * 把完整诊断写到 Download/抖音收藏/诊断.txt（覆盖写），
     * 收集卡住时用户把这个文件发回即可定位，不用截图猜。
     */
    private static void writeDiagnosticsFile() {
        final Activity a = currentActivityRef.get();
        final String text = "抖音收藏一键下载 诊断\n"
                + "时间：" + new java.util.Date() + "\n"
                + "进程：" + processName + "\n"
                + "当前页面：" + diagActivityClass + "\n"
                + diagnosticsText() + "\n"
                + "---- 已收集条目（勾选/下载/水印） ----\n"
                + itemsDetailText()
                + "---- 上轮扫描结构 ----\n"
                + diagStructure + "\n";
        log("诊断结构:\n" + diagStructure);
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Context ctx = a != null ? a.getApplicationContext() : null;
                    boolean ok = false;
                    if (ctx != null && Build.VERSION.SDK_INT >= 29) {
                        ok = writeDiagViaMediaStore(ctx, text);
                    }
                    if (!ok) {
                        File dir = fallbackDir();
                        if (dir != null && (dir.exists() || dir.mkdirs())) {
                            File f = new File(dir, "诊断.txt");
                            OutputStream out = new FileOutputStream(f);
                            try {
                                out.write(text.getBytes("UTF-8"));
                            } finally {
                                out.close();
                            }
                            ok = true;
                        }
                    }
                    log("诊断文件写入" + (ok ? "成功" : "失败")
                            + " Download/" + SAVE_DIR_NAME + "/诊断.txt");
                } catch (Throwable t) {
                    lastError = "写诊断文件: " + t;
                    log("writeDiagnosticsFile error", t);
                }
            }
        }, "DouyinFavDiag").start();
    }

    private static boolean writeDiagViaMediaStore(Context ctx, String text) {
        try {
            ContentResolver cr = ctx.getContentResolver();
            Uri collection = Uri.parse("content://media/external/downloads");
            // 先删旧的诊断.txt，保证覆盖写只有一份
            Cursor c = null;
            try {
                c = cr.query(collection,
                        new String[]{MediaStore.MediaColumns._ID},
                        MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                        new String[]{"诊断.txt"}, null);
                if (c != null) {
                    while (c.moveToNext()) {
                        long rowId = c.getLong(0);
                        try {
                            cr.delete(Uri.withAppendedPath(collection,
                                    String.valueOf(rowId)), null, null);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (c != null) {
                    try { c.close(); } catch (Throwable ignored) { }
                }
            }
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, "诊断.txt");
            values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/" + SAVE_DIR_NAME);
            Uri row = cr.insert(collection, values);
            if (row == null) return false;
            OutputStream out = cr.openOutputStream(row);
            if (out == null) return false;
            try {
                out.write(text.getBytes("UTF-8"));
            } finally {
                out.close();
            }
            return true;
        } catch (Throwable t) {
            log("writeDiagViaMediaStore error", t);
            return false;
        }
    }

    private static void toast(final String msg) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Activity a = currentActivityRef.get();
                    Context ctx = a != null ? a : null;
                    if (ctx != null) {
                        Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show();
                    }
                } catch (Throwable t) {
                    log("toast error", t);
                }
            }
        });
    }

    static void log(String msg) {
        try {
            Logger l = logger;
            if (l != null) {
                l.log("[DouyinFav] " + msg);
            } else {
                Log.i("DouyinFav", msg);
            }
        } catch (Throwable ignored) {
        }
    }

    static void log(String msg, Throwable t) {
        try {
            Logger l = logger;
            if (l != null) {
                l.log("[DouyinFav] " + msg, t);
            } else {
                Log.i("DouyinFav", msg, t);
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------- 收集：找列表 ----------------

    /** 一个待扫描的顶层条目及其来源（诊断按来源计数）。 */
    static final class TopItem {
        final Object obj;
        final String source; // Adapter/ViewHolder/tag/监听/View字段
        final boolean volatileSource; // ViewHolder 等会复用绑定，每轮都重扫
        final String container; // 来自哪个可见容器（诊断按容器计数）
        boolean trustedRoot = false; // v1.10 白名单 Aweme 列表根条目

        TopItem(Object obj, String source, boolean volatileSource) {
            this(obj, source, volatileSource, "");
        }

        TopItem(Object obj, String source, boolean volatileSource,
                String container) {
            this.obj = obj;
            this.source = source;
            this.volatileSource = volatileSource;
            this.container = container == null ? "" : container;
        }
    }

    /** 一轮扫描的来源收集器：集合 + 直接条目 + 结构诊断行。 */
    static final class ScanSources {
        final List<Collection<?>> lists = new ArrayList<Collection<?>>();
        final List<String> listSources = new ArrayList<String>();
        final List<String> listContainers = new ArrayList<String>();
        // v1.8 集合元素类名与字段路径，Aweme 列表识别/缓存用
        final List<String> listElemClasses = new ArrayList<String>();
        final List<String> listWheres = new ArrayList<String>();
        final List<Object> listAdapters = new ArrayList<Object>();
        Object currentAdapter = null;
        // 当前正在处理的可见容器键，addList/直接条目据此归属
        String currentContainer = "";
        int offscreenCells = 0; // 本轮因离屏跳过的格子数
        final List<TopItem> direct = new ArrayList<TopItem>();
        // 全视图树兜底条目（排在 Adapter 集合之后，防挤占预算）
        final List<TopItem> treeDirect = new ArrayList<TopItem>();
        final List<String> infos = new ArrayList<String>();
        final Set<Object> seenLists = Collections.newSetFromMap(
                new IdentityHashMap<Object, Boolean>());
        final Set<Object> visited = Collections.newSetFromMap(
                new IdentityHashMap<Object, Boolean>());
        int budget = 6000;

        void addList(Collection<?> c, String source, String where) {
            if (c == null || !seenLists.add(c)) return;
            lists.add(c);
            listSources.add(source);
            listContainers.add(currentContainer);
            String elem = "?";
            try {
                for (Object e : c) {
                    if (e != null) {
                        elem = e.getClass().getName();
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }
            listElemClasses.add(elem);
            listWheres.add(where);
            listAdapters.add(currentAdapter);
            infos.add("集合 来源=" + source + " 位置=" + where
                    + " 大小=" + safeSize(c) + " 元素类=" + elem);
        }
    }

    // ---------------- 可见性过滤（v1.5） ----------------
    // 个人主页是多标签页（作品/日常/评价/收藏/喜欢/足迹），相邻页
    // 预加载在视图树里。v1.4 全视图树扫描把离屏作品页也收了（实测
    // 收集 12 条全是自己作品）。v1.5 只收屏幕上真正可见的容器/格子。

    /** View 在屏幕上的可见矩形；不可见（未显示/离屏/被完全裁剪）返回 null。 */
    private static Rect visibleRectOf(View v) {
        try {
            if (v == null || !v.isShown()) return null;
            Rect r = new Rect();
            if (!v.getGlobalVisibleRect(r) || r.isEmpty()) return null;
            return r;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 是否算「当前页的可见容器/格子」：已显示，且可见宽度至少占
     * 自身宽度 50%。离屏 ViewPager 页可见宽度为 0，整页跳过；
     * 滑动切换中途两页各占一半时以占多数的那页为准。
     */
    private static boolean isMostlyVisible(View v) {
        Rect r = visibleRectOf(v);
        if (r == null) return false;
        int w = v.getWidth();
        return w > 0 && r.width() * 2 >= w;
    }

    private static String rectText(Rect r) {
        return r == null ? "无(离屏)"
                : ("[" + r.left + "," + r.top + " - " + r.right + ","
                        + r.bottom + "] 宽" + r.width() + "x高"
                        + r.height());
    }

    private static int containerAddedOf(String key) {
        AtomicInteger n = diagContainerAdded.get(key);
        return n == null ? 0 : n.get();
    }

    /** 元素类名是否 Aweme 模型（收藏列表整表识别，v1.8）。 */
    private static boolean isAwemeElemClass(String elem) {
        return elem != null && (elem.endsWith(".Aweme")
                || elem.equals("Aweme"));
    }

    private static boolean isAwemeObject(Object o) {
        return o != null && isAwemeElemClass(o.getClass().getName());
    }

    /** 集合是否收藏 Aweme 列表：元素类 Aweme 最高优先。 */
    private static boolean isAwemeList(ScanSources src, int idx) {
        return isAwemeElemClass(src.listElemClasses.get(idx));
    }

    /**
     * 按缓存的 Adapter+字段路径（如 adapter.x）反射取当前列表，
     * 抖音翻页时列表对象可能被替换，取不到再退回缓存的列表引用。
     */
    private static Collection<?> resolveCachedAwemeList() {
        try {
            Object adapter = cachedAwemeAdapterRef.get();
            String where = cachedAwemeWhere;
            if (adapter != null && where != null
                    && where.startsWith("adapter.")) {
                String path = where.substring("adapter.".length());
                if (!path.contains("(") && !path.contains("[")
                        && !path.isEmpty()) {
                    Object cur = adapter;
                    for (String seg : path.split("\\.")) {
                        if (cur == null) break;
                        cur = readField(cur, seg);
                    }
                    if (cur instanceof Collection) {
                        cachedAwemeListRef =
                                new WeakReference<Collection<?>>(
                                        (Collection<?>) cur);
                        return (Collection<?>) cur;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return cachedAwemeListRef.get();
    }

    /**
     * 在主线程抓当前页面的数据快照，然后丢到后台线程做对象图扫描。
     * 来源四路（v1.4）：Adapter 深挖（androidx 容器三层）、
     * ViewHolder/tag/点击监听兜底、Activity 字段兜底。
     * 实测背景：首页信息流完整模型能收集，收藏网格页收集到 0 条，
     * 网格格子的点击监听通常捕获 aweme id 或模型，是攻坚重点。
     */
    /** v1.9 白名单：只有收藏 Adapter 的容器允许入库。 */
    private static boolean isCollectAdapter(Object adapter) {
        return adapter != null && adapter.getClass().getName()
                .contains("CollectAwemeAdapter");
    }

    /** 容器必须挂在当前 Activity 窗口上（防旧页面缓存容器误判可见）。 */
    private static boolean isInCurrentWindow(View v, View decor) {
        try {
            return v != null && decor != null && v.isAttachedToWindow()
                    && v.getRootView() == decor.getRootView();
        } catch (Throwable t) {
            return false;
        }
    }

    private static void scanOnce() {
        try {
            Activity a = currentActivityRef.get();
            if (a == null || a.isFinishing()) return;
            if (scanRunning) return;
            diagActivityClass = a.getClass().getName();
            // v1.9 数量保险：超过上限自动停止收集
            if (ITEMS.size() >= collectCap.get()) {
                collecting = false;
                collectPausedNotFav = false;
                MAIN.removeCallbacks(COLLECT_RUNNABLE);
                toast("已收集 " + ITEMS.size() + " 条，达到上限 "
                        + collectCap.get() + " 条，已自动停止收集。"
                        + "确认还要继续就再点一次开始收集");
                log("数量保险触发 size=" + ITEMS.size()
                        + " cap=" + collectCap.get());
                updatePanel();
                return;
            }

            View decor = a.getWindow().getDecorView();
            // v1.7 容器缓存：首轮/每10轮全视图树普查确认可见容器，
            // 其余轮次只扫已确认的可见容器，不再每轮全树遍历
            int round = scanRound.incrementAndGet();
            boolean fullCensus = round == 1 || round % 10 == 0;
            List<View> recyclerViews = new ArrayList<View>();
            if (!fullCensus) {
                synchronized (cachedContainers) {
                    Iterator<WeakReference<View>> it =
                            cachedContainers.iterator();
                    while (it.hasNext()) {
                        View v = it.next().get();
                        if (v == null) {
                            it.remove();
                        } else if (isMostlyVisible(v)
                                && isInCurrentWindow(v, decor)) {
                            recyclerViews.add(v);
                        }
                    }
                }
                if (recyclerViews.isEmpty()) fullCensus = true;
            }
            if (fullCensus) {
                recyclerViews.clear();
                collectRecyclerViews(decor, recyclerViews, new int[]{0});
            }
            List<View> visibleContainers = new ArrayList<View>();
            // v1.8 Aweme 列表缓存命中（非普查轮且收藏容器仍可见）：
            // 本轮只扫收藏 Aweme 列表 + 该容器可见 ViewHolder，
            // 其他 100+ 垃圾集合整轮跳过
            View cachedAwemeView = cachedAwemeContainerRef.get();
            boolean awemeCacheHit = !fullCensus
                    && cachedAwemeView != null
                    && isMostlyVisible(cachedAwemeView)
                    && isInCurrentWindow(cachedAwemeView, decor)
                    && isCollectAdapter(cachedAwemeAdapterRef.get())
                    && resolveCachedAwemeList() != null;
            if (awemeCacheHit && !recyclerViews.contains(cachedAwemeView)) {
                recyclerViews.add(cachedAwemeView);
            }
            java.util.HashMap<String, View> containerViews =
                    new java.util.HashMap<String, View>();

            ScanSources src = new ScanSources();
            int holderCount = 0;
            int offscreenSkipped = 0;
            for (int ci = 0; ci < recyclerViews.size(); ci++) {
                View rv = recyclerViews.get(ci);
                try {
                    Object adapter = invokeNoArg(rv, "getAdapter");
                    String containerKey = rv.getClass().getName()
                            + " / Adapter=" + (adapter == null ? "null"
                                    : adapter.getClass().getName());
                    Rect visRect = visibleRectOf(rv);
                    boolean visible = isMostlyVisible(rv)
                            && isInCurrentWindow(rv, decor);
                    boolean whitelist = isCollectAdapter(adapter);
                    src.infos.add("容器#" + ci + " " + containerKey
                            + " 子View数=" + (rv instanceof ViewGroup
                                    ? ((ViewGroup) rv).getChildCount() : -1)
                            + " 可见矩形=" + rectText(visRect)
                            + (!visible ? " 离屏跳过"
                                    : whitelist ? " 白名单已扫"
                                            : " 白名单跳过")
                            + " 累计入库=" + containerAddedOf(containerKey));
                    if (!visible) {
                        // 离屏标签页（作品/喜欢等预加载页）整页跳过
                        offscreenSkipped++;
                        continue;
                    }
                    if (!whitelist) {
                        // v1.9 白名单：非 CollectAwemeAdapter 容器
                        // 一律不入库（详情页/推荐流/作品页都在此拦下）
                        diagWhitelistSkipped.incrementAndGet();
                        continue;
                    }
                    visibleContainers.add(rv);
                    containerViews.put(containerKey, rv);
                    src.currentContainer = containerKey;
                    src.currentAdapter = adapter;
                    if (awemeCacheHit && rv != cachedAwemeView) {
                        // 已确认收藏 Aweme 列表，非普查轮跳过其他容器
                        continue;
                    }
                    if (awemeCacheHit && rv == cachedAwemeView) {
                        Collection<?> awemeList =
                                resolveCachedAwemeList();
                        if (awemeList != null) {
                            src.addList(awemeList, "Adapter",
                                    cachedAwemeWhere + "(Aweme缓存)");
                        }
                        holderCount += collectFromHolders(rv, src);
                        continue;
                    }
                    if (adapter != null) {
                        List<Object[]> cachedLists;
                        synchronized (adapterListsCache) {
                            cachedLists = adapterListsCache.get(adapter);
                        }
                        if (!fullCensus && cachedLists != null) {
                            // 缓存命中：集合引用本身随抖音更新内容，
                            // 主线程不再深挖反射
                            for (Object[] e : cachedLists) {
                                src.addList((Collection<?>) e[0],
                                        (String) e[1], "adapter缓存");
                            }
                        } else {
                            int beforeLists = src.lists.size();
                            extractDeep(adapter, 0, "Adapter", "adapter",
                                    src);
                            collectAdapterItems(adapter, src);
                            List<Object[]> found =
                                    new ArrayList<Object[]>();
                            for (int li = beforeLists;
                                    li < src.lists.size(); li++) {
                                found.add(new Object[]{src.lists.get(li),
                                        src.listSources.get(li)});
                            }
                            synchronized (adapterListsCache) {
                                adapterListsCache.put(adapter, found);
                            }
                        }
                    }
                    holderCount += collectFromHolders(rv, src);
                } catch (Throwable t) {
                    lastError = "读Adapter: " + t;
                } finally {
                    src.currentContainer = "";
                    src.currentAdapter = null;
                }
            }
            // v1.9 离开收藏页自动暂停：当前页没有可见的
            // CollectAwemeAdapter 容器（详情页/推荐流/其他标签页），
            // 本轮不收集；回到收藏页下一轮自动继续
            if (visibleContainers.isEmpty()) {
                collectPausedNotFav = true;
                diagPausedRounds.incrementAndGet();
                scanCount.incrementAndGet();
                diagRvCount.set(recyclerViews.size());
                diagCollCount.set(0);
                diagTopItems.set(0);
                diagHolderCount.set(0);
                diagOffscreenSkipped.set(offscreenSkipped);
                diagDirectItems.set(0);
                diagNewScanned.set(0);
                diagAdded.set(0);
                StringBuilder psb = new StringBuilder();
                psb.append("页面=").append(diagActivityClass).append('\n');
                psb.append("已暂停：不在收藏页（无可见 "
                        + "CollectAwemeAdapter 容器），本轮不收集\n");
                for (String info : src.infos) {
                    psb.append(info).append('\n');
                }
                diagStructure = psb.toString();
                updatePanel();
                return;
            }
            collectPausedNotFav = false;
            // v1.8 更新/失效 Aweme 列表缓存：找到最大的 Aweme 元素
            // 集合就缓存其 Adapter+字段路径；普查轮找不到则失效
            if (!awemeCacheHit) {
                int bestIdx = -1;
                int bestSize = -1;
                for (int i = 0; i < src.lists.size(); i++) {
                    if (!isAwemeList(src, i)) continue;
                    if (!isCollectAdapter(src.listAdapters.get(i))) {
                        continue;
                    }
                    int sz = safeSize(src.lists.get(i));
                    if (sz > bestSize) {
                        bestSize = sz;
                        bestIdx = i;
                    }
                }
                if (bestIdx >= 0) {
                    cachedAwemeAdapterRef = new WeakReference<Object>(
                            src.listAdapters.get(bestIdx));
                    cachedAwemeListRef =
                            new WeakReference<Collection<?>>(
                                    src.lists.get(bestIdx));
                    cachedAwemeContainerKey =
                            src.listContainers.get(bestIdx);
                    cachedAwemeWhere = src.listWheres.get(bestIdx);
                    View cv = containerViews.get(cachedAwemeContainerKey);
                    cachedAwemeContainerRef =
                            new WeakReference<View>(cv);
                    src.infos.add("Aweme列表缓存：位置=" + cachedAwemeWhere
                            + " 大小=" + bestSize + " 容器="
                            + cachedAwemeContainerKey);
                    log("Aweme列表缓存 where=" + cachedAwemeWhere
                            + " size=" + bestSize);
                } else if (fullCensus) {
                    cachedAwemeAdapterRef =
                            new WeakReference<Object>(null);
                    cachedAwemeListRef =
                            new WeakReference<Collection<?>>(null);
                    cachedAwemeContainerRef =
                            new WeakReference<View>(null);
                    cachedAwemeContainerKey = "";
                    cachedAwemeWhere = "";
                }
            } else {
                src.infos.add("Aweme列表缓存命中：只扫收藏列表+可见格子"
                        + "，跳过其他集合深挖（位置=" + cachedAwemeWhere
                        + "）");
            }
            // Activity 字段兜底：v1.5 默认停用。集合挂在
            // Fragment/ViewModel 上时无法判断属于哪个标签页，
            // 会把作品列表扫进来（实测误收自己作品的来源之一）。
            if (ENABLE_ACTIVITY_FIELD_SOURCE) {
                try {
                    src.currentContainer = "Activity字段";
                    extractDeep(a, 0, "Activity字段", "activity", src);
                } catch (Throwable t) {
                    lastError = "读Activity字段: " + t;
                } finally {
                    src.currentContainer = "";
                }
            } else {
                src.infos.add("Activity字段来源：已停用"
                        + "（v1.5，无法区分标签页，防误收自己作品）");
            }

            // 更新已确认可见容器缓存，供后续轮次快速定位
            if (!visibleContainers.isEmpty()) {
                synchronized (cachedContainers) {
                    cachedContainers.clear();
                    for (View v : visibleContainers) {
                        cachedContainers.add(new WeakReference<View>(v));
                    }
                }
            }
            // 全视图树兜底：抖音网格可能是自研组件/Litho/Compose，
            // 没有 Adapter/ViewHolder 时扫所有 View 的 tag/监听/
            // contentDescription/业务对象字段，并统计业务类名频次。
            // v1.7 降为每 10 轮一次（fullCensus），其余轮次靠缓存容器
            // v1.9 全视图树普查停用：它会把详情页/推荐流的
            // tag/监听/contentDescription 条目扫进来（失控来源之一）。
            // 只允许白名单容器内的 Adapter 列表和格子入库。
            String census = "视图树普查：v1.9 已停用"
                    + "（只收 CollectAwemeAdapter 容器）\n";

            // 集合排序：元素是业务对象优先、集合大优先，
            // 避免标签栏/分类小列表抢在收藏网格前面吃预算
            List<Integer> order = new ArrayList<Integer>();
            for (int i = 0; i < src.lists.size(); i++) order.add(i);
            final ScanSources srcRef = src;
            Collections.sort(order, new Comparator<Integer>() {
                @Override
                public int compare(Integer x, Integer y) {
                    int sa = listScore(srcRef, x.intValue());
                    int sb = listScore(srcRef, y.intValue());
                    if (sa != sb) return sb - sa;
                    return safeSize(srcRef.lists.get(y.intValue()))
                            - safeSize(srcRef.lists.get(x.intValue()));
                }
            });

            List<TopItem> topItems = new ArrayList<TopItem>();
            Set<Object> seenItems = Collections.newSetFromMap(
                    new IdentityHashMap<Object, Boolean>());
            // v1.8 顶层条目优先 Aweme 对象本身：收藏 Aweme 列表
            // 整表排最前（一轮扫完），其次可见格子兜底条目，再其他
            // 集合，最后全视图树兜底。旧版 direct+垃圾集合排前面，
            // 46 条收藏 Aweme 被挤到扫描上限之外，识别极慢。
            for (int idx : order) {
                if (!isAwemeList(src, idx)) continue;
                Collection<?> list = src.lists.get(idx);
                diagWhitelistListSize.set(safeSize(list));
                String source = src.listSources.get(idx);
                String container = src.listContainers.get(idx);
                try {
                    for (Object item : new ArrayList<Object>(list)) {
                        if (item != null && seenItems.add(item)) {
                            TopItem ti = new TopItem(item, source, false,
                                    container);
                            ti.trustedRoot = true;
                            topItems.add(ti);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            for (TopItem ti : src.direct) {
                if (ti.obj != null && seenItems.add(ti.obj)) {
                    topItems.add(ti);
                }
                if (topItems.size() >= MAX_TOP_ITEMS) break;
            }
            for (int idx : order) {
                if (isAwemeList(src, idx)) continue;
                if (topItems.size() >= MAX_TOP_ITEMS) break;
                Collection<?> list = src.lists.get(idx);
                String source = src.listSources.get(idx);
                String container = src.listContainers.get(idx);
                try {
                    for (Object item : new ArrayList<Object>(list)) {
                        if (item != null && seenItems.add(item)) {
                            topItems.add(new TopItem(item, source, false,
                                    container));
                        }
                        if (topItems.size() >= MAX_TOP_ITEMS) break;
                    }
                } catch (Throwable ignored) {
                }
            }

            for (TopItem ti : src.treeDirect) {
                if (topItems.size() >= MAX_TOP_ITEMS) break;
                if (ti.obj != null && seenItems.add(ti.obj)) {
                    topItems.add(ti);
                }
            }

            // 结构诊断快照（写诊断文件用）
            StringBuilder sb = new StringBuilder();
            sb.append("页面=").append(diagActivityClass).append('\n');
            for (String info : src.infos) sb.append(info).append('\n');
            sb.append("ViewHolder数=").append(holderCount)
                    .append(" 兜底条目数=").append(src.direct.size())
                    .append(" 离屏跳过容器=").append(offscreenSkipped)
                    .append(" 离屏跳过格子=").append(src.offscreenCells)
                    .append('\n');
            sb.append(census);
            sb.append("顶层条目类名(前10):\n");
            for (int i = 0; i < Math.min(10, topItems.size()); i++) {
                sb.append("  [").append(topItems.get(i).source).append("] ")
                        .append(topItems.get(i).obj.getClass().getName())
                        .append('\n');
            }
            diagStructure = sb.toString();

            scanCount.incrementAndGet();
            diagRvCount.set(recyclerViews.size());
            diagCollCount.set(src.lists.size());
            diagTopItems.set(topItems.size());
            diagHolderCount.set(holderCount);
            diagOffscreenSkipped.set(offscreenSkipped);
            diagDirectItems.set(src.direct.size());
            if (topItems.isEmpty()) {
                diagNewScanned.set(0);
                diagAdded.set(0);
                updatePanel();
                return;
            }
            final List<TopItem> itemsSnapshot = topItems;
            scanRunning = true;
            SCAN_EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        scanItems(itemsSnapshot);
                    } catch (Throwable t) {
                        lastError = "扫描: " + t;
                        log("scanItems error", t);
                    } finally {
                        scanRunning = false;
                        updatePanel();
                    }
                }
            });
        } catch (Throwable t) {
            lastError = "收集: " + t;
            log("scanOnce error", t);
        }
    }

    /**
     * 候选列表容器识别（v1.4 放宽）：抖音网格可能用自研组件，
     * 类名不一定以 RecyclerView 结尾。
     */
    private static boolean isContainerName(String name) {
        String n = name.toLowerCase();
        return n.contains("recycler") || n.contains("gridview")
                || n.contains("listview") || n.contains("abslist")
                || n.contains("viewpager") || n.contains("staggered")
                || n.contains("masonry") || n.contains("waterfall")
                || n.contains("feedlist") || n.contains("gridlayout")
                || n.endsWith("grid") || n.contains("litho")
                || n.contains("compose");
    }

    /** Adapter 的 getCount/getItem 兜底（AbsListView 等无数据集合字段时）。 */
    private static void collectAdapterItems(Object adapter, ScanSources src) {
        try {
            Object countObj = invokeNoArg(adapter, "getCount");
            if (!(countObj instanceof Number)) {
                countObj = invokeNoArg(adapter, "getItemCount");
            }
            if (!(countObj instanceof Number)) return;
            int count = Math.min(((Number) countObj).intValue(), 500);
            if (count <= 0) return;
            Method getItem = null;
            Class<?> c = adapter.getClass();
            while (c != null && getItem == null) {
                try {
                    getItem = c.getDeclaredMethod("getItem", int.class);
                    getItem.setAccessible(true);
                } catch (NoSuchMethodException e) {
                    c = c.getSuperclass();
                }
            }
            if (getItem == null) return;
            List<Object> items = new ArrayList<Object>();
            for (int i = 0; i < count; i++) {
                try {
                    Object item = getItem.invoke(adapter, Integer.valueOf(i));
                    if (item != null) items.add(item);
                } catch (Throwable ignored) {
                    break;
                }
            }
            if (!items.isEmpty()) {
                src.addList(items, "Adapter", "adapter.getItem()");
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 全视图树普查：统计业务类名频次（View 类/tag 类/监听类/
     * View 字段里的业务对象类），收集 tag/监听/业务字段对象作
     * 兜底条目，contentDescription 里若含视频 id 直接入库。
     * 返回写进诊断文件的普查文本（类名频次前 20 + 容器候选）。
     */
    private static String censusViewTree(View root, ScanSources src) {
        Map<String, Integer> freq = new HashMap<String, Integer>();
        List<String> containers = new ArrayList<String>();
        List<String> descSamples = new ArrayList<String>();
        int[] counter = new int[]{0};
        censusWalk(root, src, freq, containers, descSamples, counter);
        List<Map.Entry<String, Integer>> sorted =
                new ArrayList<Map.Entry<String, Integer>>(freq.entrySet());
        Collections.sort(sorted,
                new Comparator<Map.Entry<String, Integer>>() {
                    @Override
                    public int compare(Map.Entry<String, Integer> a,
                                       Map.Entry<String, Integer> b) {
                        return b.getValue().intValue()
                                - a.getValue().intValue();
                    }
                });
        StringBuilder sb = new StringBuilder();
        sb.append("视图树可见节点数=").append(counter[0])
                .append(" 候选容器(可见)=").append(containers).append('\n');
        sb.append("业务类名频次(前20):\n");
        for (int i = 0; i < Math.min(20, sorted.size()); i++) {
            sb.append("  ").append(sorted.get(i).getValue()).append(" x ")
                    .append(sorted.get(i).getKey()).append('\n');
        }
        if (!descSamples.isEmpty()) {
            sb.append("contentDescription样本: ").append(descSamples)
                    .append('\n');
        }
        return sb.toString();
    }

    private static void censusWalk(View v, ScanSources src,
                                   Map<String, Integer> freq,
                                   List<String> containers,
                                   List<String> descSamples,
                                   int[] counter) {
        try {
            if (v == null || counter[0]++ > 4000) return;
            // 只扫可见子树：离屏标签页整棵剪掉，自己面板也跳过
            if (PANEL_TAG.equals(v.getTag())) return;
            if (visibleRectOf(v) == null) return;
            String clsName = v.getClass().getName();
            if (isAppObject(v)) bumpFreq(freq, clsName);
            if (v instanceof ViewGroup) {
                int childCount = ((ViewGroup) v).getChildCount();
                if (isContainerName(clsName) || childCount >= 8) {
                    containers.add(clsName + "(子" + childCount + ")");
                }
            }
            // contentDescription：含 id 就入库，样本进诊断
            try {
                CharSequence cd = v.getContentDescription();
                if (cd != null && cd.length() > 0) {
                    String text = cd.toString();
                    if (descSamples.size() < 5) {
                        descSamples.add(text.length() > 60
                                ? text.substring(0, 60) : text);
                    }
                    String digits = findLooseIdIn(text);
                    if (digits != null) {
                        Candidate cand = new Candidate();
                        cand.noteLooseId(digits);
                        cand.setTitle(text, 2);
                        if (cand.storable()) {
                            int before = ITEMS.size();
                            storeItem(cand, null);
                            if (ITEMS.size() > before) {
                                diagSrcTag.incrementAndGet();
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            // tag / 监听 / View 字段里的业务对象
            try {
                Object tag = v.getTag();
                if (tag != null && !(tag instanceof String)
                        && !(tag instanceof Number)) {
                    bumpFreq(freq, tag.getClass().getName());
                    if (src.treeDirect.size() < 400) {
                        src.treeDirect.add(new TopItem(tag, "tag", true,
                                src.currentContainer));
                    }
                }
            } catch (Throwable ignored) {
            }
            try {
                Object info = readField(v, "mListenerInfo");
                if (info != null) {
                    Object click = readField(info, "mOnClickListener");
                    if (click != null) {
                        bumpFreq(freq, click.getClass().getName());
                        if (src.treeDirect.size() < 400) {
                            src.treeDirect.add(new TopItem(click, "监听",
                                    true, src.currentContainer));
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            if (isAppObject(v)) {
                Class<?> c = v.getClass();
                while (c != null && c != Object.class
                        && !c.getName().startsWith("android.")) {
                    try {
                        for (Field f : c.getDeclaredFields()) {
                            if (Modifier.isStatic(f.getModifiers())) continue;
                            if (f.getType().isPrimitive()) continue;
                            try {
                                f.setAccessible(true);
                                Object val = f.get(v);
                                if (val != null && isAppObject(val)
                                        && !(val instanceof View)) {
                                    bumpFreq(freq,
                                            val.getClass().getName());
                                    if (src.treeDirect.size() < 400) {
                                        src.treeDirect.add(new TopItem(val,
                                                "View字段", true,
                                                src.currentContainer));
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    } catch (Throwable t) {
                        break;
                    }
                    c = c.getSuperclass();
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                int n = g.getChildCount();
                for (int i = 0; i < n; i++) {
                    censusWalk(g.getChildAt(i), src, freq, containers,
                            descSamples, counter);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void bumpFreq(Map<String, Integer> freq, String name) {
        Integer n = freq.get(name);
        freq.put(name, Integer.valueOf(n == null ? 1 : n.intValue() + 1));
    }

    /** 在一段文本里找 18-20 位、以 6-9 开头的数字串（疑似 aweme id）。 */
    private static String findLooseIdIn(String text) {
        int i = 0;
        while (i < text.length()) {
            if (Character.isDigit(text.charAt(i))) {
                int j = i;
                while (j < text.length()
                        && Character.isDigit(text.charAt(j))) {
                    j++;
                }
                String run = text.substring(i, j);
                if (isLooseId(run)) return run;
                i = j;
            } else {
                i++;
            }
        }
        return null;
    }

    /**
     * ViewHolder 兜底：遍历 RecyclerView 可见子 View，拿 ViewHolder、
     * 子 View 及其后代的 tag、点击/长按监听对象，全部作为顶层条目。
     * 网格格子的监听通常捕获 aweme id 或整个模型。
     * 返回拿到的 ViewHolder 数。
     */
    private static int collectFromHolders(View rv, ScanSources src) {
        int holders = 0;
        if (!(rv instanceof ViewGroup)) return 0;
        ViewGroup g = (ViewGroup) rv;
        int n = Math.min(g.getChildCount(), 60);
        Set<String> holderClasses = new LinkedHashSet<String>();
        for (int i = 0; i < n; i++) {
            try {
                View child = g.getChildAt(i);
                if (child == null) continue;
                // 格子本身必须真正可见（可见宽度≥自身 50%），
                // 离屏页的格子整格跳过
                if (!isMostlyVisible(child)) {
                    src.offscreenCells++;
                    continue;
                }
                Object holder = invokeOneArg(rv, "getChildViewHolder", child);
                if (holder != null) {
                    holders++;
                    holderClasses.add(holder.getClass().getName());
                    src.direct.add(new TopItem(holder, "ViewHolder", true,
                            src.currentContainer));
                    // ViewHolder.itemView 的 tag/监听在下面子 View 扫描里覆盖
                }
                collectTagsAndListeners(child, src, new int[]{0});
            } catch (Throwable ignored) {
            }
        }
        if (!holderClasses.isEmpty()) {
            src.infos.add("ViewHolder类=" + holderClasses);
        }
        return holders;
    }

    /** 扫描一个子 View 树里的 tag 和点击/长按监听（节点数受控）。 */
    private static void collectTagsAndListeners(View v, ScanSources src,
                                                int[] counter) {
        try {
            if (v == null || counter[0]++ > 200) return;
            // 格子已在入口按 50% 宽度过滤；后代只要有可见矩形即可，
            // 完全离屏/被裁掉的后代整棵剪掉
            if (visibleRectOf(v) == null) return;
            try {
                Object tag = v.getTag();
                if (tag != null && !(tag instanceof String)
                        && !(tag instanceof Number)) {
                    src.direct.add(new TopItem(tag, "tag", true,
                            src.currentContainer));
                }
            } catch (Throwable ignored) {
            }
            // View.mListenerInfo 里的 mOnClickListener/mOnLongClickListener：
            // 监听对象（常为 lambda/匿名类）捕获的字段里常有 id/模型
            try {
                Object info = readField(v, "mListenerInfo");
                if (info != null) {
                    Object click = readField(info, "mOnClickListener");
                    if (click != null) {
                        src.direct.add(new TopItem(click, "监听", true,
                                src.currentContainer));
                    }
                    Object longClick = readField(info, "mOnLongClickListener");
                    if (longClick != null && longClick != click) {
                        src.direct.add(new TopItem(longClick, "监听", true,
                                src.currentContainer));
                    }
                }
            } catch (Throwable ignored) {
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                int n = g.getChildCount();
                for (int i = 0; i < n; i++) {
                    collectTagsAndListeners(g.getChildAt(i), src, counter);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static Object readField(Object target, String name) {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static void collectRecyclerViews(View v, List<View> out,
                                             int[] counter) {
        try {
            if (v == null || counter[0]++ > 5000) return;
            if (PANEL_TAG.equals(v.getTag())) return;
            String name = v.getClass().getName();
            if (isContainerName(name)) {
                out.add(v);
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                int n = g.getChildCount();
                for (int i = 0; i < n; i++) {
                    collectRecyclerViews(g.getChildAt(i), out, counter);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static Object invokeNoArg(Object target, String method) {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Method m = c.getDeclaredMethod(method);
                m.setAccessible(true);
                return m.invoke(target);
            } catch (NoSuchMethodException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static Object invokeOneArg(Object target, String method,
                                       Object arg) {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                for (Method m : c.getDeclaredMethods()) {
                    if (!m.getName().equals(method)) continue;
                    if (m.getParameterTypes().length != 1) continue;
                    if (!m.getParameterTypes()[0].isInstance(arg)) continue;
                    m.setAccessible(true);
                    return m.invoke(target, arg);
                }
            } catch (Throwable t) {
                return null;
            }
            c = c.getSuperclass();
        }
        return null;
    }

    /**
     * 深挖数据集合（v1.4）：从 Adapter/Activity 出发 descend 三层，
     * 业务对象和 androidx/kotlin 容器都进（ListAdapter 的
     * AsyncListDiffer.mList、ConcatAdapter 子 Adapter、Paging、
     * FragmentManager/ViewModel 等），找 Collection/Map/
     * SparseArray/Object[]。identity set 防环，总预算受控。
     */
    private static void extractDeep(Object obj, int depth, String source,
                                    String where, ScanSources src) {
        try {
            if (obj == null || depth > 3) return;
            if (src.budget-- <= 0) return;
            if (!src.visited.add(obj)) return;

            if (obj instanceof Collection) {
                handleCollection((Collection<?>) obj, depth, source, where,
                        src);
                return;
            }
            if (obj instanceof Map) {
                List<Object> values = new ArrayList<Object>();
                try {
                    values.addAll(((Map<?, ?>) obj).values());
                } catch (Throwable ignored) {
                }
                handleCollection(values, depth, source, where + "(Map值)",
                        src);
                return;
            }
            if (obj instanceof SparseArray) {
                SparseArray<?> sa = (SparseArray<?>) obj;
                List<Object> values = new ArrayList<Object>();
                try {
                    for (int i = 0; i < sa.size() && i < 1000; i++) {
                        Object v = sa.valueAt(i);
                        if (v != null) values.add(v);
                    }
                } catch (Throwable ignored) {
                }
                handleCollection(values, depth, source,
                        where + "(SparseArray值)", src);
                return;
            }
            if (obj instanceof SparseLongArray) {
                SparseLongArray sa = (SparseLongArray) obj;
                List<Object> values = new ArrayList<Object>();
                try {
                    for (int i = 0; i < sa.size() && i < 1000; i++) {
                        values.add(Long.valueOf(sa.valueAt(i)));
                    }
                } catch (Throwable ignored) {
                }
                if (!values.isEmpty()) {
                    src.addList(values, source, where + "(SparseLongArray值)");
                }
                return;
            }
            if (obj.getClass().isArray() && obj instanceof Object[]) {
                List<Object> values = new ArrayList<Object>();
                for (Object e : (Object[]) obj) {
                    if (e != null) values.add(e);
                }
                handleCollection(values, depth, source, where + "(数组)",
                        src);
                return;
            }
            if (obj instanceof String || obj instanceof Number
                    || obj instanceof Boolean || obj instanceof View
                    || obj instanceof Context) {
                return;
            }

            // 白名单 getter：数据列表和子 Adapter
            String[] getters = {"getData", "getItems", "getList", "getDatas",
                    "getCurrentList", "getSnapshot", "getAdapter",
                    "getAdapters", "getDiffer", "getPagingDataDiffer"};
            for (String gname : getters) {
                try {
                    Object r = invokeNoArg(obj, gname);
                    if (r != null && r != obj) {
                        extractDeep(r, depth + 1, source,
                                where + "." + gname + "()", src);
                    }
                } catch (Throwable ignored) {
                }
            }

            Class<?> c = obj.getClass();
            while (c != null && c != Object.class) {
                Field[] fields;
                try {
                    fields = c.getDeclaredFields();
                } catch (Throwable t) {
                    break;
                }
                for (Field f : fields) {
                    if (src.budget <= 0) return;
                    try {
                        if (Modifier.isStatic(f.getModifiers())) continue;
                        Class<?> ft = f.getType();
                        if (ft.isPrimitive()) continue;
                        f.setAccessible(true);
                        Object v = f.get(obj);
                        if (v == null) continue;
                        if (v instanceof View || v instanceof Context
                                || v instanceof Handler
                                || v instanceof Looper
                                || v instanceof Thread
                                || v instanceof ClassLoader
                                || v instanceof String
                                || v instanceof Number
                                || v instanceof Boolean) {
                            continue;
                        }
                        // v1.8 剪枝：Fragment/FragmentManager/组件管理
                        // 等字段里全是垃圾集合（诊断 118 个集合大半
                        // 来自这里），不 descend，收藏列表在 Adapter
                        // 直接字段里不受影响
                        String fn = f.getName();
                        String tn = v.getClass().getName();
                        if (fn.equals("mFragmentManager")
                                || fn.equals("mChildFragmentManager")
                                || fn.equals("componentsManager")
                                || fn.equals("stateManager")
                                || fn.equals("mLifecycleRegistry")
                                || fn.equals("mLayoutInflater")
                                || fn.equals("mObservable")
                                || fn.equals("mMonitors")
                                || tn.endsWith("FragmentManager")
                                || tn.endsWith("Fragment")
                                || tn.contains("LifecycleRegistry")) {
                            continue;
                        }
                        if (v instanceof Collection || v instanceof Map
                                || v instanceof SparseArray
                                || v instanceof SparseLongArray
                                || v.getClass().isArray()) {
                            extractDeep(v, depth + 1, source,
                                    where + "." + f.getName(), src);
                        } else if (depth < 3 && isDescendable(v)) {
                            extractDeep(v, depth + 1, source,
                                    where + "." + f.getName(), src);
                        }
                    } catch (Throwable ignored) {
                    }
                }
                c = c.getSuperclass();
            }
        } catch (Throwable t) {
            lastError = "深挖集合: " + t;
        }
    }

    /**
     * 处理一个集合：元素若是子 Adapter（ConcatAdapter 场景），
     * 逐个继续深挖而不是当数据条目；否则登记为数据集合。
     */
    private static void handleCollection(Collection<?> col, int depth,
                                         String source, String where,
                                         ScanSources src) {
        try {
            boolean looksLikeAdapters = false;
            int checked = 0;
            for (Object e : col) {
                if (e == null) continue;
                if (++checked > 5) break;
                if (e.getClass().getName().endsWith("Adapter")) {
                    looksLikeAdapters = true;
                    break;
                }
            }
            if (looksLikeAdapters && depth < 3) {
                for (Object e : new ArrayList<Object>(col)) {
                    if (e != null) {
                        extractDeep(e, depth + 1, source,
                                where + "[子Adapter]", src);
                    }
                }
                return;
            }
            src.addList(col, source, where);
        } catch (Throwable ignored) {
        }
    }

    /** 是否值得在提取阶段 descend（业务对象 + androidx/kotlin 容器）。 */
    private static boolean isDescendable(Object v) {
        String n = v.getClass().getName();
        if (n.startsWith("android.view.") || n.startsWith("android.widget.")
                || n.startsWith("android.content.")
                || n.startsWith("android.os.")
                || n.startsWith("java.lang.") || n.startsWith("java.io.")
                || n.startsWith("dalvik.")) {
            return false;
        }
        return true;
    }

    /** 是否值得反射扫描的业务对象（排除框架类）。 */
    private static boolean isAppObject(Object v) {
        String n = v.getClass().getName();
        return !(n.startsWith("android.") || n.startsWith("androidx.")
                || n.startsWith("java.") || n.startsWith("javax.")
                || n.startsWith("kotlin.") || n.startsWith("dalvik.")
                || n.startsWith("com.google.android.material."));
    }

    /** androidx 容器对象也允许在对象图扫描里 descend（包装层）。 */
    private static boolean isContainerObject(Object v) {
        String n = v.getClass().getName();
        return n.startsWith("androidx.recyclerview.")
                || n.startsWith("androidx.paging.")
                || n.startsWith("androidx.fragment.")
                || n.startsWith("androidx.lifecycle.");
    }

    // ---------------- 收集：对象图扫描 ----------------

    private static int safeSize(Collection<?> c) {
        try {
            return c == null ? 0 : c.size();
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 集合打分：元素是业务对象（非字符串/数字/框架类）的集合优先。 */
    private static int collectionScore(Collection<?> c) {
        try {
            if (c == null || c.isEmpty()) return -1;
            for (Object e : c) {
                if (e == null) continue;
                if (isAwemeObject(e)) return 1000;
                if (e instanceof String || e instanceof Number
                        || e instanceof Boolean) {
                    return 0;
                }
                return isAppObject(e) ? 2 : 1;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    /**
     * 集合排序分（v1.8）：元素类 Aweme 最高优先整表先扫；
     * CollectAwemeAdapter 容器里的其他集合不跟着沾光（诊断里
     * 该 Adapter 下还有一堆 Fragment 垃圾集合）。
     */
    private static int listScore(ScanSources src, int idx) {
        if (isAwemeList(src, idx)) return 1000;
        return collectionScore(src.lists.get(idx));
    }

    /**
     * 扫描一轮顶层条目。每个条目独立预算；没扫过的排最前，
     * 已扫过的隔 90 秒才重扫。ViewHolder/tag/监听等易复用来源
     * 每轮都重扫（同一 Holder 往下刷会绑新条目），不进已扫记录。
     * 新增入库按来源计数，定位收藏网格页哪条路通。
     */
    private static void scanItems(List<TopItem> topItems) {
        long now = System.currentTimeMillis();
        List<TopItem> queue = new ArrayList<TopItem>();
        List<TopItem> stale = new ArrayList<TopItem>();
        for (TopItem ti : topItems) {
            if (ti.volatileSource) {
                queue.add(ti);
                continue;
            }
            Long last;
            synchronized (SCANNED_ITEMS) {
                last = SCANNED_ITEMS.get(ti.obj);
            }
            if (last == null) {
                queue.add(ti);
            } else if (now - last.longValue() >= RESCAN_AFTER_MS) {
                stale.add(ti);
            }
        }
        queue.addAll(stale);
        // v1.8 Aweme 对象本身排最前，防单轮上限把收藏条目截掉
        Collections.sort(queue, new Comparator<TopItem>() {
            @Override
            public int compare(TopItem a, TopItem b) {
                boolean aw = isAwemeObject(a.obj);
                boolean bw = isAwemeObject(b.obj);
                return aw == bw ? 0 : (aw ? -1 : 1);
            }
        });
        if (queue.size() > MAX_ITEMS_PER_ROUND) {
            queue = new ArrayList<TopItem>(
                    queue.subList(0, MAX_ITEMS_PER_ROUND));
        }

        roundRootSeen.set(0);
        roundRootAccepted.set(0);
        roundRootRejected.set(0);
        // v1.7 顶层条目 4 线程分片并行扫描（后台，不阻塞主线程）
        final AtomicInteger scanned = new AtomicInteger(0);
        final AtomicInteger newScanned = new AtomicInteger(0);
        final AtomicInteger added = new AtomicInteger(0);
        final CountDownLatch latch = new CountDownLatch(queue.size());
        for (final TopItem ti : queue) {
            ITEM_SCAN_EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        scanOneTopItem(ti, scanned, newScanned, added);
                    } catch (Throwable t) {
                        lastError = "扫描条目: " + t;
                    } finally {
                        latch.countDown();
                    }
                }
            });
        }
        try {
            latch.await(ROUND_BUDGET_MS, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
        }
        diagNewScanned.set(newScanned.get());
        diagAdded.set(added.get());
        diagLastRoundRoot = "根看" + roundRootSeen.get()
                + " 接受" + roundRootAccepted.get()
                + " 拒绝" + roundRootRejected.get();
        // v1.9 数量保险：本轮扫完达到上限立即自动停止收集
        if (collecting && ITEMS.size() >= collectCap.get()) {
            collecting = false;
            collectPausedNotFav = false;
            MAIN.removeCallbacks(COLLECT_RUNNABLE);
            toast("已收集 " + ITEMS.size() + " 条，达到上限 "
                    + collectCap.get() + " 条，已自动停止收集。"
                    + "确认还要继续就再点一次开始收集");
            log("数量保险触发(轮末) size=" + ITEMS.size()
                    + " cap=" + collectCap.get());
        }
        if (added.get() > 0 || newScanned.get() > 0) {
            log("扫描一轮: 条目" + topItems.size() + " 新扫"
                    + newScanned.get() + " 新增" + added.get()
                    + " 已收集" + ITEMS.size()
                    + " 来源 Adapter=" + diagSrcAdapter.get()
                    + " Holder=" + diagSrcHolder.get()
                    + " tag=" + diagSrcTag.get()
                    + " 监听=" + diagSrcListener.get()
                    + " Activity=" + diagSrcActivity.get()
                    + " View字段=" + diagSrcView.get());
        }
        updatePanel();
    }

    private static void scanOneTopItem(TopItem ti, AtomicInteger scanned,
                                       AtomicInteger newScanned,
                                       AtomicInteger added) {
        boolean isFresh = ti.volatileSource;
        if (!ti.volatileSource) {
            synchronized (SCANNED_ITEMS) {
                isFresh = !SCANNED_ITEMS.containsKey(ti.obj);
            }
        }
        // v1.7 浅提取 id 快速跳过：已收集且有地址+vid 的条目不再深扫
        try {
            String sid = shallowId(ti.obj);
            if (sid != null) {
                FavItem ex = ITEMS.get(sid);
                if (ex != null && ex.vid != null) {
                    boolean hasUrl;
                    synchronized (ex) {
                        hasUrl = !ex.urls.isEmpty();
                    }
                    if (hasUrl) {
                        if (ti.trustedRoot) {
                            diagRootSeen.incrementAndGet();
                            diagRootAccepted.incrementAndGet();
                            roundRootSeen.incrementAndGet();
                            roundRootAccepted.incrementAndGet();
                        }
                        scanned.incrementAndGet();
                        if (isFresh) newScanned.incrementAndGet();
                        markScanned(ti);
                        return;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        ScanCtx ctx = new ScanCtx();
        try {
            Candidate cand = scanCandidate(ti.obj, 0, ctx);
            if (cand != null) cand.trustedRoot = ti.trustedRoot;
            boolean ok = cand != null && cand.storable();
            if (ti.trustedRoot) {
                diagRootSeen.incrementAndGet();
                roundRootSeen.incrementAndGet();
                if (ok) {
                    diagRootAccepted.incrementAndGet();
                    roundRootAccepted.incrementAndGet();
                } else {
                    roundRootRejected.incrementAndGet();
                    String rr = cand == null ? "noId" : cand.rejectReason;
                    if ("nonVideo".equals(rr)) {
                        diagRootRejectNonVideo.incrementAndGet();
                    } else if ("relation".equals(rr)) {
                        diagRootRejectRelation.incrementAndGet();
                    } else if ("noId".equals(rr)) {
                        diagRootRejectNoId.incrementAndGet();
                    } else {
                        diagRootRejectOther.incrementAndGet();
                    }
                }
            }
            if (ok) {
                storeItem(cand, ctx);
            } else if (ctx.stored == 0) {
                if (cand == null || cand.id == null) {
                    diagDropNoId.incrementAndGet();
                }
            }
        } catch (Throwable t) {
            lastError = "扫描条目: " + t;
        }
        scanned.incrementAndGet();
        if (isFresh) newScanned.incrementAndGet();
        added.addAndGet(ctx.added);
        if (ctx.added > 0) {
            if ("Adapter".equals(ti.source)) {
                diagSrcAdapter.addAndGet(ctx.added);
            } else if ("ViewHolder".equals(ti.source)) {
                diagSrcHolder.addAndGet(ctx.added);
            } else if ("tag".equals(ti.source)) {
                diagSrcTag.addAndGet(ctx.added);
            } else if ("监听".equals(ti.source)) {
                diagSrcListener.addAndGet(ctx.added);
            } else if ("View字段".equals(ti.source)) {
                diagSrcView.addAndGet(ctx.added);
            } else {
                diagSrcActivity.addAndGet(ctx.added);
            }
            if (!ti.container.isEmpty()) {
                AtomicInteger n = diagContainerAdded.get(ti.container);
                if (n == null) {
                    n = new AtomicInteger(0);
                    AtomicInteger prev = diagContainerAdded
                            .putIfAbsent(ti.container, n);
                    if (prev != null) n = prev;
                }
                n.addAndGet(ctx.added);
            }
        }
        if (!(ctx.exhausted() && ctx.stored == 0)) {
            markScanned(ti);
        }
    }

    private static void markScanned(TopItem ti) {
        if (!ti.volatileSource) {
            synchronized (SCANNED_ITEMS) {
                SCANNED_ITEMS.put(ti.obj,
                        Long.valueOf(System.currentTimeMillis()));
            }
        }
    }

    /** 浅层（深度<=2）找可靠 aweme id，用于已收集条目快速跳过。 */
    private static String shallowId(Object obj) {
        try {
            return shallowIdInner(obj, 0, null,
                    Collections.newSetFromMap(
                            new IdentityHashMap<Object, Boolean>()));
        } catch (Throwable t) {
            return null;
        }
    }

    private static String shallowIdInner(Object obj, int depth, String hint,
                                         Set<Object> visited) {
        if (obj == null || depth > 2) return null;
        if (obj instanceof String) {
            String s = ((String) obj).trim();
            return idPriorityOf(hint) >= 1 && isDigitId(s) ? s : null;
        }
        if (obj instanceof Number) {
            String s = String.valueOf(((Number) obj).longValue());
            return idPriorityOf(hint) >= 1 && isDigitId(s) ? s : null;
        }
        if (obj instanceof Collection || obj instanceof Map
                || obj instanceof View) {
            return null;
        }
        if (!visited.add(obj)) return null;
        if (depth > 0 && !isAppObject(obj) && !isContainerObject(obj)) {
            return null;
        }
        for (Object[] fh : fieldsOf(obj.getClass())) {
            Field f = (Field) fh[0];
            String hint2 = (String) fh[1];
            if (fieldScore(hint2) < 0) continue;
            try {
                Object v = f.get(obj);
                if (v == null) continue;
                String r = shallowIdInner(v, depth + 1, hint2, visited);
                if (r != null) return r;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /** 类字段+hint 缓存（按相关性排序），免去每轮反复枚举/读注解。 */
    private static List<Object[]> fieldsOf(Class<?> cls) {
        List<Object[]> cached = fieldCache.get(cls);
        if (cached != null) return cached;
        List<Object[]> list = new ArrayList<Object[]>();
        Class<?> c = cls;
        while (c != null && c != Object.class) {
            try {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    try {
                        f.setAccessible(true);
                    } catch (Throwable ignored) {
                    }
                    list.add(new Object[]{f, hintOf(f)});
                }
            } catch (Throwable t) {
                break;
            }
            c = c.getSuperclass();
        }
        Collections.sort(list, new Comparator<Object[]>() {
            @Override
            public int compare(Object[] a, Object[] b) {
                return fieldScore((String) b[1])
                        - fieldScore((String) a[1]);
            }
        });
        List<Object[]> prev = fieldCache.putIfAbsent(cls, list);
        return prev != null ? prev : list;
    }

    private static Candidate scanCandidate(Object obj, int depth, ScanCtx ctx) {
        Candidate cand = new Candidate();
        scanObject(obj, depth, cand, ctx, null);
        return cand;
    }

    /** v1.9 嵌套隔离：relation/相关推荐等字段整棵不 descend。 */
    private static boolean isRelationHint(String hint) {
        if (hint == null) return false;
        String h = hint.toLowerCase();
        return h.contains("relation") || h.contains("related")
                || h.contains("recommend") || h.contains("similar")
                || h.contains("author_works") || h.contains("more_works")
                || h.contains("retain_analysis");
    }

    private static void scanObject(Object obj, int depth, Candidate cand,
                                   ScanCtx ctx, String hint) {
        try {
            if (obj == null || depth > MAX_DEPTH) return;
            if (isRelationHint(hint)) return;
            if (ctx.exhausted()) return;
            ctx.objectCount++;

            if (obj instanceof String) {
                handleString((String) obj, hint, cand);
                return;
            }
            if (obj instanceof Number) {
                long numVal = ((Number) obj).longValue();
                String hl = hint == null ? "" : hint.toLowerCase();
                // v1.9 非视频证据：时长 / 作品类型 / 直播标记
                if (hl.contains("duration") && !hl.contains("music")
                        && !hl.contains("author")) {
                    if (!cand.durationKnown
                            || numVal > cand.durationValue) {
                        cand.durationKnown = true;
                        cand.durationValue = numVal;
                    }
                } else if (hl.contains("bit_rate")
                        || hl.contains("bitrate")) {
                    if (numVal > 1000 && cand.metaBitrate <= 0) {
                        cand.metaBitrate = numVal;
                    }
                } else if (hl.contains("is_h265")
                        || hl.contains("is_hevc")
                        || hl.contains("ish265")) {
                    if (numVal > 0) cand.metaCodec = "HEVC";
                } else if (isExactToken(hl, "width")) {
                    if (numVal > 0 && numVal < 10000) {
                        cand.metaWidth = (int) numVal;
                    }
                } else if (isExactToken(hl, "height")) {
                    if (numVal > 0 && numVal < 10000) {
                        cand.metaHeight = (int) numVal;
                    }
                } else if (hl.contains("aweme_type")
                        || hl.contains("awemetype")) {
                    // 68 = 图文作品（抖音 aweme_type 已知取值）
                    if (numVal == 68) cand.explicitNonVideo = true;
                } else if ((hl.contains("is_live")
                        || hl.contains("live_status")
                        || hl.contains("islive"))
                        && !hl.contains("author")
                        && !hl.contains("user")) {
                    if (numVal > 0) cand.explicitNonVideo = true;
                }
                String s = String.valueOf(numVal);
                int p = idPriorityOf(hint);
                if (p >= 0) {
                    if (isDigitId(s)) cand.setId(s, p);
                } else if (isLooseId(s) && !isUserHint(hint)) {
                    cand.noteLooseId(s);
                }
                return;
            }
            if (obj instanceof Boolean || obj instanceof Character
                    || obj instanceof Enum || obj instanceof Class) {
                return;
            }
            if (obj instanceof JSONObject) {
                if (!ctx.visited.add(obj)) return;
                JSONObject jo = (JSONObject) obj;
                Iterator<String> keys = jo.keys();
                while (keys.hasNext() && !ctx.exhausted()) {
                    String k = keys.next();
                    Object v = jo.opt(k);
                    scanObject(v, depth + 1, cand, ctx, k);
                }
                return;
            }
            if (obj instanceof Map) {
                if (!ctx.visited.add(obj)) return;
                for (Map.Entry<?, ?> e : ((Map<?, ?>) obj).entrySet()) {
                    if (ctx.exhausted()) break;
                    String k = e.getKey() instanceof String
                            ? (String) e.getKey() : hint;
                    scanObject(e.getValue(), depth + 1, cand, ctx, k);
                }
                return;
            }
            if (obj instanceof Collection) {
                scanCollection((Collection<?>) obj, depth, cand, ctx, hint);
                return;
            }
            Class<?> cls = obj.getClass();
            if (cls.isArray()) {
                if (obj instanceof Object[]) {
                    List<Object> asList = new ArrayList<Object>();
                    for (Object e : (Object[]) obj) asList.add(e);
                    scanCollection(asList, depth, cand, ctx, hint);
                }
                return;
            }
            // 根对象（ViewHolder/监听/tag）无论什么类都扫字段；
            // 深层只扫业务对象和 androidx 容器包装层，防对象图爆炸
            if (depth > 0 && !isAppObject(obj) && !isContainerObject(obj)) {
                return;
            }
            if (obj instanceof View) return;
            if (!ctx.visited.add(obj)) return;

            // 字段+hint 走类缓存（已按相关性排序）：video/play/
            // download/aweme 等先扫，author/music/statistics 等
            // 与下载无关的大对象跳过，避免预算被无关对象图吃完
            List<Object[]> fieldList = fieldsOf(cls);
            for (Object[] fhPair : fieldList) {
                if (ctx.exhausted()) break;
                Field f = (Field) fhPair[0];
                String fh = (String) fhPair[1];
                int score = fieldScore(fh);
                // 已凑齐 id + 多个地址时，无关字段不再深挖
                if (cand.valid() && cand.urls.size() >= 4 && score <= 0) {
                    continue;
                }
                // v1.9 relation/相关推荐字段整棵跳过，嵌套子作品不入库
                if (isRelationHint(fh)) {
                    diagRelationFieldSkipped.incrementAndGet();
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object v = f.get(obj);
                    if (v == null) continue;
                    String fhLower = fh.toLowerCase();
                    if (fhLower.contains("play_addr")
                            || fhLower.contains("playaddr")) {
                        cand.hasPlayAddr = true;
                    }
                    if ((fhLower.equals("video")
                            || fhLower.contains(" video")
                            || fhLower.contains("\"video\""))
                            && isAppObject(v)) {
                        cand.hasVideoObject = true;
                    }
                    if (fhLower.contains("image_infos")
                            && v instanceof Collection
                            && !((Collection<?>) v).isEmpty()) {
                        // v1.10 弱证据:视频作品也可能带封面图集,
                        // 不能当图文过滤(曾误杀收藏根条目)
                        cand.hasImages = true;
                    }
                    if (score < 0 && !(v instanceof String)
                            && !(v instanceof Number)) {
                        continue; // 无关大对象：不 descend
                    }
                    // hint 带上祖先字段名（play_addr/download_addr/
                    // video 等），供地址分类和 vid 提取判断来源
                    String combined = hint == null || hint.length() > 120
                            ? fh : hint + " " + fh;
                    scanObject(v, depth + 1, cand, ctx, combined);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            lastError = "扫描对象: " + t;
        }
    }

    /**
     * 集合处理：字符串/数字集合（如 url_list）并入当前候选；
     * 对象集合（如作品列表、码率列表）逐个当子候选扫——
     * 子候选自己凑齐 id+地址就单独入库，否则把地址/标题并回父候选。
     */
    private static void scanCollection(Collection<?> col, int depth,
                                       Candidate cand, ScanCtx ctx,
                                       String hint) {
        List<Object> snapshot;
        try {
            snapshot = new ArrayList<Object>(col);
        } catch (Throwable t) {
            return;
        }
        int seen = 0;
        for (Object e : snapshot) {
            if (ctx.exhausted()) break;
            if (e == null) continue;
            if (++seen > 300) break; // 超大集合（评论等）不无限扫
            if (e instanceof String || e instanceof Number) {
                scanObject(e, depth + 1, cand, ctx, hint);
            } else {
                // v1.9 嵌套隔离：子候选绝不单独入库，只并回父候选。
                // 顶层集合元素本身由 scanOneTopItem 逐个入库；
                // Aweme 内部 relation/推荐列表的嵌套作品在此被挡住
                // （relation 字段已在 scanObject 入口整棵跳过）。
                Candidate sub = scanCandidate(e, depth + 1, ctx);
                // bit_rate 条目自带编码/码率，应用到它的地址上
                sub.applyOwnMetaToUrls();
                cand.mergeFrom(sub);
            }
        }
    }

    /**
     * 字段相关性打分：正分优先 descend，负分是与下载无关的大对象
     * （作者/音乐/统计/评论/分享/地点等），只看字符串/数字不深挖。
     * 注意只按字段名/注解判断，顶层 id/title 字段本身是正分不会误杀。
     */
    private static int fieldScore(String hint) {
        if (hint == null) return 0;
        String h = hint.toLowerCase();
        if (h.contains("download")) return 100;
        if (h.contains("play_addr") || h.contains("playaddr")
                || h.contains("play")) return 90;
        if (h.contains("video")) return 80;
        if (h.contains("aweme")) return 70;
        if (h.contains("bit_rate") || h.contains("bitrate")) return 60;
        if (h.contains("url")) return 50;
        if (h.contains("desc") || h.contains("title")
                || h.contains("caption")) return 40;
        if (h.contains("author") || h.contains("music")
                || h.contains("statistic") || h.contains("comment")
                || h.contains("share") || h.contains("poi")
                || h.contains("avatar") || h.contains("follower")
                || h.contains("following") || h.contains("commerce")
                || h.contains("anchor") || h.contains("sticker")
                || h.contains("hashtag") || h.contains("challenge")
                || h.contains("related") || h.contains("recommend")
                || h.contains("similar") || h.contains("author_works")
                || h.contains("relation") || h.contains("risk")
                || h.contains("user")) {
            return -10;
        }
        if (h.equals("id") || h.contains("aid") || h.contains("_id")) {
            return 30;
        }
        return 0;
    }

    /** 字段名 + 注解里的序列化名（如 Gson 的 @SerializedName("aweme_id")）。 */
    private static String hintOf(Field f) {
        String name = f.getName();
        try {
            java.lang.annotation.Annotation[] anns = f.getDeclaredAnnotations();
            if (anns != null && anns.length > 0) {
                StringBuilder sb = new StringBuilder(name);
                for (java.lang.annotation.Annotation a : anns) {
                    sb.append(' ').append(a.toString());
                }
                return sb.toString();
            }
        } catch (Throwable ignored) {
        }
        return name;
    }

    /** id 字段优先级：awemeId/aweme_id/aid 最高，裸 id 次之，非 id 字段 -1。 */
    private static int idPriorityOf(String hint) {
        if (hint == null) return -1;
        String h = hint.toLowerCase();
        if (h.contains("awemeid") || h.contains("aweme_id")
                || h.contains("itemid") || h.contains("item_id")) {
            return 3;
        }
        // 按 token 判断 aid/id，祖先 hint 拼接后也能认；排除 uid/user
        String[] tokens = h.split("[^a-z0-9_]+");
        boolean hasAid = false;
        boolean hasId = false;
        for (String t : tokens) {
            if (t.equals("aid")) hasAid = true;
            if (t.equals("id")) hasId = true;
            if (t.equals("uid") || t.equals("user_id")) return -1;
        }
        if (hasAid) return 3;
        if (hasId) return h.contains("user") ? -1 : 1;
        return -1;
    }

    /** vid 字段判断：vid/video_id/videoId，或 play/download/video 下的 uri。 */
    private static int vidPriorityOf(String hint) {
        if (hint == null) return -1;
        String h = hint.toLowerCase();
        String[] tokens = h.split("[^a-z0-9_]+");
        for (String t : tokens) {
            if (t.equals("vid") || t.equals("video_id")
                    || t.equals("videoid")) {
                return 3;
            }
        }
        if (h.contains("uri") && (h.contains("play")
                || h.contains("download") || h.contains("video"))) {
            return 2;
        }
        return -1;
    }

    /** vid 值形态：字母数字混合（常见 v 开头），区别于纯数字 aweme id。 */
    private static boolean isVidValue(String s) {
        if (s == null || s.length() < 10 || s.length() > 80) return false;
        boolean hasLetter = false;
        boolean hasDigit = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (Character.isLetter(ch)) hasLetter = true;
            else if (Character.isDigit(ch)) hasDigit = true;
            else if (ch != '_' && ch != '-') return false;
        }
        return hasLetter && hasDigit;
    }

    /** 从播放地址 query 里提取 video_id= 作为 vid 兜底。 */
    private static String vidFromUrl(String url) {
        try {
            int i = url.indexOf("video_id=");
            if (i < 0) return null;
            String rest = url.substring(i + "video_id=".length());
            int end = rest.length();
            for (int j = 0; j < rest.length(); j++) {
                char ch = rest.charAt(j);
                if (ch == '&' || ch == '#' || ch == '"') {
                    end = j;
                    break;
                }
            }
            String v = rest.substring(0, end);
            return isVidValue(v) ? v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isExactToken(String hintLower, String token) {
        for (String t : hintLower.split("[^a-z0-9_]+")) {
            if (t.equals(token)) return true;
        }
        return false;
    }

    /** 音频单独流地址特征：明确排除，不能当视频下（黑屏只有声音）。 */
    private static boolean isAudioUrl(String s, String hint) {
        String u = s.toLowerCase();
        if (u.contains("mime_type=audio") || u.contains("/audio/")
                || u.contains("audio_") || u.contains(".m4a")
                || u.contains(".mp3") || u.contains(".aac")
                || u.contains("audio_id=")) {
            return true;
        }
        String h = hint == null ? "" : hint.toLowerCase();
        return h.contains("audio") && (h.contains("addr")
                || h.contains("url") || h.contains("track")
                || h.contains("stream"));
    }

    private static boolean isTitleHint(String hint) {
        if (hint == null) return false;
        String h = hint.toLowerCase();
        return h.contains("desc") || h.contains("title")
                || h.contains("caption");
    }

    private static boolean isDigitId(String s) {
        if (s == null || s.length() < 15 || s.length() > 20) return false;
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) return false;
        }
        return true;
    }

    private static boolean isLooseId(String s) {
        return s != null && s.length() >= 18 && s.length() <= 20
                && isDigitId(s) && s.charAt(0) >= '6' && s.charAt(0) <= '9';
    }

    private static boolean isUserHint(String hint) {
        if (hint == null) return false;
        String h = hint.toLowerCase();
        return h.contains("uid") || h.contains("user")
                || h.contains("author") || h.contains("sec_uid")
                || h.contains("secuid");
    }

    private static boolean isCoverUrl(String s, String hint) {
        String u = s.toLowerCase();
        if (hint != null) {
            String h = hint.toLowerCase();
            if (h.contains("cover") || h.contains("poster")
                    || h.contains("thumb") || h.contains("origin_cover")) {
                return true;
            }
        }
        return u.contains(".jpg") || u.contains(".png")
                || u.contains(".webp") || u.contains("douyinpic");
    }

    /**
     * 视频直链判定（收紧版）。用户实测：收集到的地址下载回来是
     * text/html，说明 douyin.com/video/{id} 这类网页/分享页地址被
     * 旧版的 /video/ 特征误判成直链。现在：网页/分享域名一律排除；
     * 只接受 CDN 直链主机，或强播放端点特征。
     */
    private static boolean isVideoUrl(String s) {
        String u = s.toLowerCase();
        if (u.contains(".jpg") || u.contains(".png")
                || u.contains(".webp") || u.contains(".jpeg")
                || u.contains(".gif")) {
            return false;
        }
        String host = "";
        try {
            String h = new URL(s).getHost();
            if (h != null) host = h.toLowerCase();
        } catch (Throwable t) {
            return false;
        }
        // 网页/分享域名：是页面不是文件，绝不入库当下载地址
        if (host.equals("douyin.com") || host.endsWith(".douyin.com")
                || host.equals("iesdouyin.com")
                || host.endsWith(".iesdouyin.com")
                || host.contains("douyinpay")
                || host.equals("amemv.com") || host.endsWith(".amemv.com")) {
            return false;
        }
        // CDN 直链主机
        boolean cdnHost = host.contains("douyinvod")
                || host.contains("zjcdn") || host.contains("bytecdn")
                || host.contains("snssdk") || host.contains("bytevcloud")
                || host.contains("volccdn") || host.contains("ixigua")
                || host.contains("pstatp") && u.contains("/video/");
        if (cdnHost) {
            return u.contains("/video/") || u.contains(".mp4")
                    || u.contains("mime_type=video")
                    || u.contains("playwm") || u.contains("/play")
                    || u.contains("video_id=");
        }
        // 非 CDN 主机只认强特征（/video/ 本身不够，网页地址也有）
        return u.contains(".mp4") || u.contains("mime_type=video")
                || u.contains("/aweme/v1/play") || u.contains("video_id=");
    }

    private static void handleString(String raw, String hint, Candidate cand) {
        if (raw == null) return;
        if (isRelationHint(hint)) return;
        String s = raw.trim();
        if (s.isEmpty()) return;
        if (s.startsWith("http://") || s.startsWith("https://")) {
            if (isAudioUrl(s, hint)) {
                // 音频单独流：记元数据但不进下载地址集合
                UrlMeta m = cand.urlMeta.get(s);
                if (m == null) {
                    m = new UrlMeta();
                    cand.urlMeta.put(s, m);
                }
                m.audioOnly = true;
                return;
            }
            if (isVideoUrl(s)) {
                cand.urls.add(s);
                String h = hint == null ? "" : hint.toLowerCase();
                // v1.8 水印按来源分类，不按字符串：download_addr
                // 来源的 CDN 直链不含 playwm 但内容带水印（用户实测
                // 误判无水印）；只有 play_addr 来源/播放端点算
                // 无水印候选，其余未知来源下载时按带水印计。
                if (h.contains("download")) {
                    cand.downloadUrls.add(s);
                } else if (h.contains("play_addr")
                        || h.contains("playaddr")
                        || (s.contains("/aweme/v1/play/")
                                && !s.contains("playwm"))) {
                    cand.playUrls.add(s);
                }
                String v = vidFromUrl(s);
                if (v != null) cand.setVid(v, 1);
            } else if (isCoverUrl(s, hint)) {
                cand.hasCover = true;
            }
            return;
        }
        // v1.7 video vid（vid/video_id 字段，或 play/download 下的 uri）
        int vp = vidPriorityOf(hint);
        if (vp >= 0 && isVidValue(s)) {
            cand.setVid(s, vp);
            return;
        }
        int p = idPriorityOf(hint);
        if (p >= 0 && isDigitId(s)) {
            cand.setId(s, p);
            return;
        }
        // 宽松 id：18-20 位、以 6-9 开头的纯数字串先记候选和次数，
        // 同条目内有标题/封面/视频地址作证据时才启用（ensureLooseId）
        if (isLooseId(s) && !isUserHint(hint)) {
            cand.noteLooseId(s);
            return;
        }
        // 编码/档位字符串：codec_type、gear_name、quality 等
        {
            String hl2 = hint == null ? "" : hint.toLowerCase();
            if (hl2.contains("codec") || hl2.contains("gear")
                    || hl2.contains("quality")
                    || hl2.contains("encode")) {
                String v = s.toLowerCase();
                if (v.contains("bytevc") || v.contains("hevc")
                        || v.contains("h265") || v.contains("265")) {
                    cand.metaCodec = "HEVC";
                } else if (v.contains("h264") || v.contains("avc")
                        || v.contains("264")) {
                    if (cand.metaCodec.isEmpty()) {
                        cand.metaCodec = "H264";
                    }
                }
                if (v.contains("1080") && cand.metaHeight <= 0) {
                    cand.metaHeight = 1080;
                } else if (v.contains("720") && cand.metaHeight <= 0) {
                    cand.metaHeight = 720;
                } else if (v.contains("540") && cand.metaHeight <= 0) {
                    cand.metaHeight = 540;
                } else if (v.contains("360") && cand.metaHeight <= 0) {
                    cand.metaHeight = 360;
                }
                return;
            }
        }
        if (isTitleHint(hint) && s.length() <= 300) {
            cand.setTitle(s, 2);
            return;
        }
        // 兜底标题：含中文或空格、长度适中的字符串里取最长的
        if (s.length() >= 4 && s.length() <= 120
                && (containsCjk(s) || s.contains(" "))
                && !s.contains("://")) {
            cand.setTitle(s, 1);
        }
    }

    private static boolean containsCjk(String s) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= 0x4E00 && ch <= 0x9FFF) return true;
        }
        return false;
    }

    private static void trimSet(LinkedHashSet<String> set, int max) {
        while (set.size() > max) {
            Iterator<String> it = set.iterator();
            String last = null;
            while (it.hasNext()) last = it.next();
            if (last == null) break;
            set.remove(last);
        }
    }

    private static void storeItem(Candidate cand, ScanCtx ctx) {
        try {
            if (cand == null || cand.id == null) return;
            cand.applyOwnMetaToUrls();
            synchronized (STORE_LOCK) {
                // 保留全部候选地址：play_addr 来源排最前，其次本次
                // 收集的，download_addr 来源（带水印）排最后
                LinkedHashSet<String> merged = new LinkedHashSet<String>();
                merged.addAll(cand.playUrls);
                merged.addAll(cand.urls);
                merged.addAll(cand.downloadUrls);
                FavItem existing = ITEMS.get(cand.id);
                // v1.9 vid 双重去重：同 vid 不同 id 视为同一视频，
                // 合并到先入库的那条，不再新建（诊断实测同 vid
                // 两条 id 不同、文件重复）
                if (existing == null && cand.vid != null) {
                    String otherId = VID_INDEX.get(cand.vid);
                    if (otherId != null) {
                        existing = ITEMS.get(otherId);
                        if (existing != null) {
                            diagDupVid.incrementAndGet();
                        }
                    }
                }
                if (existing == null) {
                    // v1.9 数量保险：达到上限拒绝新入库
                    if (ITEMS.size() >= collectCap.get()) {
                        diagCapRefused.incrementAndGet();
                        return;
                    }
                    FavItem created =
                            new FavItem(cand.id, cand.title, merged);
                    created.vid = cand.vid;
                    created.playUrls =
                            new LinkedHashSet<String>(cand.playUrls);
                    created.downloadUrls =
                            new LinkedHashSet<String>(cand.downloadUrls);
                    for (Map.Entry<String, UrlMeta> e
                            : cand.urlMeta.entrySet()) {
                        created.urlMeta.put(e.getKey(),
                                e.getValue().copy());
                    }
                    ITEMS.put(cand.id, created);
                    if (cand.vid != null) {
                        VID_INDEX.put(cand.vid, cand.id);
                    }
                    if (ctx != null) ctx.added++;
                    if (cand.looseUsed) diagLooseStored.incrementAndGet();
                    if (merged.isEmpty()) diagDropNoUrl.incrementAndGet();
                } else {
                    synchronized (existing) {
                        merged.addAll(existing.urls);
                        trimSet(merged, 40);
                        existing.urls = merged;
                        LinkedHashSet<String> play =
                                new LinkedHashSet<String>(cand.playUrls);
                        play.addAll(existing.playUrls);
                        trimSet(play, 40);
                        existing.playUrls = play;
                        LinkedHashSet<String> dl =
                                new LinkedHashSet<String>(
                                        cand.downloadUrls);
                        dl.addAll(existing.downloadUrls);
                        trimSet(dl, 40);
                        existing.downloadUrls = dl;
                        if (cand.vid != null && existing.vid == null) {
                            existing.vid = cand.vid;
                        }
                        for (Map.Entry<String, UrlMeta> e
                                : cand.urlMeta.entrySet()) {
                            UrlMeta m = existing.urlMeta.get(e.getKey());
                            if (m == null) {
                                existing.urlMeta.put(e.getKey(),
                                        e.getValue().copy());
                            } else {
                                m.mergeFrom(e.getValue());
                            }
                        }
                    }
                    if (cand.vid != null
                            && !VID_INDEX.containsKey(cand.vid)) {
                        VID_INDEX.put(cand.vid, existing.id);
                    }
                    if (cand.title != null && !cand.title.isEmpty()
                            && !"relation".equalsIgnoreCase(
                                    cand.title.trim())) {
                        existing.title = cand.title;
                    }
                }
                if (ctx != null) ctx.stored++;
            }
        } catch (Throwable t) {
            lastError = "入库: " + t;
        }
    }

    // ---------------- v1.12 下载当前 ----------------
    // 独立手动触发路径：刷到喜欢的视频点「下载当前」，只下正在
    // 播放的那一条。不加入收藏收集列表（不污染收藏计数/选择列表），
    // 但共用下载管线（去水印优先/H.264优先/音频流排除/视频轨
    // 校验/同 id·vid 跳过）。收藏收集白名单逻辑完全不动。

    /** 当前播放候选格子：可见矩形评分 + 绑定的数据对象引用。 */
    static final class CurrentCell {
        final List<Object> objects = new ArrayList<Object>();
        // Adapter 列表按 position 取的条目单独放：position 偏移时
        // 可能取错，只在格子自身对象凑不出 id、或 id 一致时才用
        final List<Object> adapterObjects = new ArrayList<Object>();
        double score = 0;
        String desc = "";
        String note = "";
    }

    private static void downloadCurrent() {
        try {
            if (dlRemaining.get() > 0) {
                toast("正在下载中，等这一批下完再点下载当前");
                return;
            }
            if (!currentScanRunning.compareAndSet(false, true)) {
                toast("正在识别当前视频，稍等一下");
                return;
            }
            Activity a = currentActivityRef.get();
            if (a == null || a.isFinishing()) {
                currentScanRunning.set(false);
                toast("没找到当前视频，停在视频播放页再试");
                return;
            }
            // 主线程抓快照：可见容器/格子矩形 + 绑定的对象引用；
            // 对象图扫描放后台，防卡播放
            final StringBuilder diag = new StringBuilder();
            diag.append("页面=").append(a.getClass().getName()).append('\n');
            final List<CurrentCell> cells;
            try {
                cells = snapshotCurrentCells(a, diag);
            } catch (Throwable t) {
                currentScanRunning.set(false);
                lastError = "下载当前快照: " + t;
                diagCurrentInfo = diag.toString() + "快照失败: " + t;
                log("downloadCurrent snapshot error", t);
                toast("没找到当前视频，停在视频播放页再试");
                writeDiagnosticsFile();
                return;
            }
            toast("正在识别当前视频…");
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        resolveAndDownloadCurrent(cells, diag);
                    } catch (Throwable t) {
                        lastError = "下载当前: " + t;
                        log("resolveAndDownloadCurrent error", t);
                        toast("没找到当前视频，停在视频播放页再试");
                    } finally {
                        currentScanRunning.set(false);
                    }
                }
            }, "DouyinFavCurrent").start();
        } catch (Throwable t) {
            currentScanRunning.set(false);
            lastError = "下载当前: " + t;
            log("downloadCurrent error", t);
        }
    }

    /**
     * 主线程快照当前页候选格子。挑选原则：可见面积越大、中心越
     * 接近屏幕中心越像正在播放的那条；ViewPager 用 currentItem
     * 对位置，position 对不上的预加载格子直接排除；离屏格子
     * visibleRect 为空自然排除。面积太小的格子（收藏网格等）
     * 不算「当前播放」，要求至少占屏 20%。
     */
    private static List<CurrentCell> snapshotCurrentCells(Activity a,
            StringBuilder diag) {
        List<CurrentCell> cells = new ArrayList<CurrentCell>();
        View decor = a.getWindow().getDecorView();
        Rect decorRect = visibleRectOf(decor);
        int screenW = decorRect != null ? decorRect.width()
                : Math.max(1, decor.getWidth());
        int screenH = decorRect != null ? decorRect.height()
                : Math.max(1, decor.getHeight());
        double screenArea = Math.max(1.0, (double) screenW * screenH);
        double centerX = decorRect != null ? decorRect.centerX()
                : screenW / 2.0;
        double centerY = decorRect != null ? decorRect.centerY()
                : screenH / 2.0;
        double diagLen = Math.max(1.0,
                Math.hypot(screenW, screenH));

        List<View> containers = new ArrayList<View>();
        collectRecyclerViews(decor, containers, new int[]{0});
        Set<View> seenChildren = Collections.newSetFromMap(
                new IdentityHashMap<View, Boolean>());
        int containerShown = 0;
        for (View rv : containers) {
            try {
                if (!isMostlyVisible(rv)
                        || !isInCurrentWindow(rv, decor)) {
                    continue;
                }
                Rect rvRect = visibleRectOf(rv);
                if (rvRect == null) continue;
                double rvAreaRatio = rvRect.width()
                        * (double) rvRect.height() / screenArea;
                if (rvAreaRatio < 0.20) continue;
                Object adapter = invokeNoArg(rv, "getAdapter");
                int currentItem = -1;
                Object ci = invokeNoArg(rv, "getCurrentItem");
                if (ci instanceof Number) {
                    currentItem = ((Number) ci).intValue();
                }
                if (containerShown < 12) {
                    diag.append("容器 ").append(rv.getClass().getName())
                            .append(" Adapter=").append(adapter == null
                                    ? "null"
                                    : adapter.getClass().getName())
                            .append(" 可见=").append(rectText(rvRect))
                            .append(" currentItem=").append(currentItem)
                            .append(" 子View=").append(rv instanceof ViewGroup
                                    ? ((ViewGroup) rv).getChildCount() : -1)
                            .append('\n');
                    containerShown++;
                }
                // Adapter 里的 Aweme 列表（按 position/currentItem 取条目用）
                List<List<Object>> awemeLists =
                        new ArrayList<List<Object>>();
                if (adapter != null) {
                    try {
                        ScanSources src = new ScanSources();
                        src.budget = 3000;
                        src.currentAdapter = adapter;
                        extractDeep(adapter, 0, "Adapter", "adapter", src);
                        collectAdapterItems(adapter, src);
                        for (int i = 0; i < src.lists.size(); i++) {
                            if (!isAwemeList(src, i)) continue;
                            List<Object> snap = new ArrayList<Object>();
                            try {
                                for (Object e : src.lists.get(i)) {
                                    snap.add(e);
                                    if (snap.size() >= 500) break;
                                }
                            } catch (Throwable ignored) {
                            }
                            if (!snap.isEmpty()) awemeLists.add(snap);
                        }
                    } catch (Throwable ignored) {
                    }
                }
                // ViewPager 当前页兜底：格子绑定拿不到时按
                // currentItem 从 Adapter Aweme 列表取
                if (currentItem >= 0 && !awemeLists.isEmpty()) {
                    CurrentCell pagerCell = new CurrentCell();
                    pagerCell.score = rvAreaRatio * 100.0 + 40.0;
                    pagerCell.desc = "ViewPager currentItem="
                            + currentItem + " 容器="
                            + rv.getClass().getSimpleName();
                    for (List<Object> list : awemeLists) {
                        if (currentItem < list.size()
                                && list.get(currentItem) != null) {
                            pagerCell.adapterObjects.add(
                                    list.get(currentItem));
                        }
                    }
                    if (!pagerCell.adapterObjects.isEmpty()) {
                        cells.add(pagerCell);
                    }
                }
                if (!(rv instanceof ViewGroup)) continue;
                ViewGroup g = (ViewGroup) rv;
                int n = Math.min(g.getChildCount(), 30);
                for (int i = 0; i < n; i++) {
                    try {
                        View child = g.getChildAt(i);
                        if (child == null || PANEL_TAG.equals(child.getTag())) {
                            continue;
                        }
                        Rect r = visibleRectOf(child);
                        if (r == null) continue; // 离屏预加载页排除
                        double areaRatio = r.width() * (double) r.height()
                                / screenArea;
                        if (areaRatio < 0.20) continue;
                        Object holder = invokeOneArg(rv,
                                "getChildViewHolder", child);
                        int position = holderPosition(holder);
                        // ViewPager 预加载的下一条 position 对不上，排除
                        if (currentItem >= 0 && position >= 0
                                && position != currentItem) {
                            continue;
                        }
                        if (!seenChildren.add(child)) continue;
                        double dist = Math.hypot(r.centerX() - centerX,
                                r.centerY() - centerY);
                        CurrentCell cell = new CurrentCell();
                        cell.score = areaRatio * 100.0
                                - dist / diagLen * 30.0
                                + rvAreaRatio * 10.0
                                + (currentItem >= 0
                                        && position == currentItem
                                        ? 50.0 : 0.0);
                        cell.desc = "格子 容器="
                                + rv.getClass().getSimpleName()
                                + " Adapter=" + (adapter == null ? "null"
                                        : adapter.getClass().getSimpleName())
                                + " position=" + position
                                + " 可见=" + rectText(r);
                        if (holder != null) cell.objects.add(holder);
                        // 格子子树 tag/监听（常捕获 Aweme 或 id）
                        try {
                            ScanSources tsrc = new ScanSources();
                            collectTagsAndListeners(child, tsrc,
                                    new int[]{0});
                            for (TopItem ti : tsrc.direct) {
                                if (ti.obj != null) {
                                    cell.objects.add(ti.obj);
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                        // 格子子树 View 字段里直接挂的 Aweme 对象
                        collectViewAwemeObjects(child, cell.objects,
                                new int[]{0});
                        if (position >= 0) {
                            for (List<Object> list : awemeLists) {
                                if (position < list.size()
                                        && list.get(position) != null) {
                                    cell.adapterObjects.add(
                                            list.get(position));
                                }
                            }
                        }
                        if (!cell.objects.isEmpty()
                                || !cell.adapterObjects.isEmpty()) {
                            cells.add(cell);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable t) {
                log("snapshotCurrentCells container error", t);
            }
        }
        // 详情页兜底：Activity 字段里直接挂的 Aweme（分数最低，
        // 只在格子都凑不出 id 时才轮到它）
        try {
            List<Object> actAwemes = new ArrayList<Object>();
            collectAwemeFieldObjects(a, actAwemes, 0,
                    Collections.newSetFromMap(
                            new IdentityHashMap<Object, Boolean>()));
            if (!actAwemes.isEmpty()) {
                CurrentCell cell = new CurrentCell();
                cell.score = 10.0;
                cell.desc = "Activity字段 Aweme数=" + actAwemes.size();
                cell.objects.addAll(actAwemes);
                cells.add(cell);
            }
        } catch (Throwable ignored) {
        }
        diag.append("候选格子数=").append(cells.size()).append('\n');
        return cells;
    }

    /** ViewHolder 的 adapter position，拿不到返回 -1。 */
    private static int holderPosition(Object holder) {
        if (holder == null) return -1;
        String[] methods = new String[]{"getBindingAdapterPosition",
                "getAdapterPosition", "getAbsoluteAdapterPosition",
                "getLayoutPosition"};
        for (String m : methods) {
            try {
                Object v = invokeNoArg(holder, m);
                if (v instanceof Number) {
                    int pos = ((Number) v).intValue();
                    if (pos >= 0) return pos;
                }
            } catch (Throwable ignored) {
            }
        }
        return -1;
    }

    /** 格子子树里 View 字段/tag 直接挂的 Aweme 对象（节点受控）。 */
    private static void collectViewAwemeObjects(View v, List<Object> out,
            int[] counter) {
        try {
            if (v == null || counter[0]++ > 150) return;
            if (PANEL_TAG.equals(v.getTag())) return;
            if (visibleRectOf(v) == null) return;
            try {
                Object tag = v.getTag();
                if (isAwemeObject(tag) && !out.contains(tag)) {
                    out.add(tag);
                }
            } catch (Throwable ignored) {
            }
            if (isAppObject(v)) {
                for (Object[] fh : fieldsOf(v.getClass())) {
                    try {
                        Object val = ((Field) fh[0]).get(v);
                        if (isAwemeObject(val) && !out.contains(val)) {
                            out.add(val);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                int n = g.getChildCount();
                for (int i = 0; i < n; i++) {
                    collectViewAwemeObjects(g.getChildAt(i), out, counter);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 对象字段里直接挂的 Aweme（深度<=2，详情页兜底用）。 */
    private static void collectAwemeFieldObjects(Object obj,
            List<Object> out, int depth, Set<Object> visited) {
        try {
            if (obj == null || depth > 2 || out.size() >= 8) return;
            if (!visited.add(obj)) return;
            for (Object[] fh : fieldsOf(obj.getClass())) {
                if (out.size() >= 8) return;
                String hint = (String) fh[1];
                if (isRelationHint(hint)) continue;
                try {
                    Object val = ((Field) fh[0]).get(obj);
                    if (val == null) continue;
                    if (isAwemeObject(val)) {
                        if (!out.contains(val)) out.add(val);
                    } else if (depth < 2 && isAppObject(val)
                            && !(val instanceof View)
                            && !(val instanceof Collection)
                            && !(val instanceof Map)) {
                        collectAwemeFieldObjects(val, out, depth + 1,
                                visited);
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 后台：按分数试候选格子，第一个凑出可靠 id 的就是当前条。 */
    private static void resolveAndDownloadCurrent(
            List<CurrentCell> cells, StringBuilder diag) {
        Collections.sort(cells, new Comparator<CurrentCell>() {
            @Override
            public int compare(CurrentCell x, CurrentCell y) {
                return Double.compare(y.score, x.score);
            }
        });
        int tried = 0;
        for (CurrentCell cell : cells) {
            if (tried >= 8) break;
            tried++;
            Candidate cand = null;
            try {
                cand = resolveCurrentCell(cell);
            } catch (Throwable t) {
                cell.note = "扫描异常 " + t;
                log("resolveCurrentCell error", t);
            }
            diag.append("候选#").append(tried)
                    .append(" 分数=").append(Math.round(cell.score))
                    .append(' ').append(cell.desc)
                    .append(" 对象数=").append(cell.objects.size())
                    .append("+").append(cell.adapterObjects.size())
                    .append(" 结果=").append(cand == null
                            ? ("无 (" + cell.note + ")")
                            : ("id=" + cand.id))
                    .append('\n');
            if (cand == null) continue;
            FavItem item = favItemFromCandidate(cand);
            String titleShort = shortTitle(item.title);
            // 同 id/vid 已下载跳过并提示（文件已存在也算）
            boolean already = false;
            FavItem inItems = ITEMS.get(item.id);
            if (inItems != null && inItems.done) already = true;
            if (item.vid != null && DOWNLOADED_VIDS.contains(item.vid)) {
                already = true;
            }
            if (!already) {
                try {
                    Activity a = currentActivityRef.get();
                    Context ctx = a != null
                            ? a.getApplicationContext() : null;
                    if (ctx != null && alreadyExists(ctx, item.id)) {
                        already = true;
                        if (item.vid != null) {
                            DOWNLOADED_VIDS.add(item.vid);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            diagCurrentInfo = "识别到当前视频 id=" + item.id
                    + " 标题=" + titleShort
                    + " 来源=" + cell.desc
                    + (already ? "（已下载，跳过）" : "（开始下载）")
                    + "\n" + diag.toString();
            log("下载当前 id=" + item.id + " title=" + titleShort
                    + " already=" + already + " cell=" + cell.desc);
            if (already) {
                toast("这条已经下载过了，跳过：《" + titleShort + "》");
                return;
            }
            List<FavItem> targets = new ArrayList<FavItem>();
            targets.add(item);
            // Toast 带标题前20字，让超人核对下的是不是正在看的这条；
            // 不加入 ITEMS 收藏列表，只走共用下载管线
            startDownloadTargets(targets, "当前《" + titleShort + "》");
            return;
        }
        diagCurrentInfo = "没找到当前视频\n" + diag.toString();
        log("下载当前失败：候选格子 " + cells.size() + " 个都没凑出 id\n"
                + diag.toString());
        toast("没找到当前视频，停在视频播放页再试");
        writeDiagnosticsFile();
    }

    /**
     * 扫一个格子的绑定对象拼候选：先扫格子自身对象（Holder/tag/
     * 监听/Aweme 字段），多个对象 id 冲突时按 Aweme 对象/可靠 id/
     * 有地址加权投票，只合并同 id 或无 id 的候选，防串到下一条；
     * 格子自身凑不出 id 时才用 Adapter 按 position 取的条目。
     */
    private static Candidate resolveCurrentCell(CurrentCell cell) {
        Candidate cand = scanCurrentObjects(cell.objects, cell);
        if (cand == null && !cell.adapterObjects.isEmpty()) {
            cand = scanCurrentObjects(cell.adapterObjects, cell);
            if (cand != null) {
                cell.note = "Adapter position 条目";
            }
        }
        if (cand == null) return null;
        if (cand.title != null
                && "relation".equalsIgnoreCase(cand.title.trim())) {
            cell.note = "relation 标题，丢弃";
            return null;
        }
        if (cand.explicitNonVideo && cand.playUrls.isEmpty()
                && !cand.hasPlayAddr) {
            cell.note = "当前是图文/直播，不是视频";
            return null;
        }
        cand.trustedRoot = true; // id-only 也下，管线里补地址
        return cand;
    }

    private static Candidate scanCurrentObjects(List<Object> objects,
            CurrentCell cell) {
        if (objects == null || objects.isEmpty()) {
            if (cell.note.isEmpty()) cell.note = "无绑定对象";
            return null;
        }
        // Aweme 对象排最前，扫描预算先给最可靠的
        List<Object> ordered = new ArrayList<Object>(objects);
        Collections.sort(ordered, new Comparator<Object>() {
            @Override
            public int compare(Object x, Object y) {
                boolean xw = isAwemeObject(x);
                boolean yw = isAwemeObject(y);
                return xw == yw ? 0 : (xw ? -1 : 1);
            }
        });
        List<Candidate> cands = new ArrayList<Candidate>();
        Set<Object> seen = Collections.newSetFromMap(
                new IdentityHashMap<Object, Boolean>());
        int scanned = 0;
        for (Object obj : ordered) {
            if (obj == null || !seen.add(obj)) continue;
            if (++scanned > 48) break;
            try {
                Candidate c = scanCandidate(obj, 0, new ScanCtx());
                if (c != null) cands.add(c);
            } catch (Throwable ignored) {
            }
        }
        // id 投票：Aweme 对象/可靠 id 字段/有地址/有 vid 加权
        Map<String, Integer> votes = new HashMap<String, Integer>();
        Map<String, Boolean> idFromAweme =
                new HashMap<String, Boolean>();
        for (int i = 0; i < cands.size(); i++) {
            Candidate c = cands.get(i);
            c.ensureLooseId();
            if (c.id == null) continue;
            int w = 10 + Math.max(0, c.idPriority) * 5
                    + (c.urls.isEmpty() ? 0 : 10)
                    + (c.vid != null ? 5 : 0);
            Integer old = votes.get(c.id);
            votes.put(c.id, Integer.valueOf(
                    (old == null ? 0 : old.intValue()) + w));
        }
        // Aweme 对象扫出的 id 额外加权（ordered 前段是 Aweme，
        // 但 cands 与 ordered 不一一对应，单独再扫 Aweme 对象确认）
        for (Object obj : ordered) {
            if (!isAwemeObject(obj)) continue;
            try {
                String sid = shallowId(obj);
                if (sid != null && votes.containsKey(sid)) {
                    votes.put(sid, Integer.valueOf(
                            votes.get(sid).intValue() + 30));
                    idFromAweme.put(sid, Boolean.TRUE);
                }
            } catch (Throwable ignored) {
            }
        }
        String bestId = null;
        int bestVote = -1;
        for (Map.Entry<String, Integer> e : votes.entrySet()) {
            if (e.getValue().intValue() > bestVote) {
                bestVote = e.getValue().intValue();
                bestId = e.getKey();
            }
        }
        if (bestId == null) {
            if (cell.note.isEmpty()) {
                cell.note = "绑定对象里没凑出 id（扫了"
                        + scanned + "个对象）";
            }
            return null;
        }
        Candidate merged = new Candidate();
        for (Candidate c : cands) {
            if (c.id == null || bestId.equals(c.id)) {
                merged.mergeFrom(c);
            }
        }
        merged.id = bestId;
        if (merged.idPriority < 1
                && Boolean.TRUE.equals(idFromAweme.get(bestId))) {
            merged.idPriority = 1;
        }
        return merged;
    }

    /** 候选 -> 独立 FavItem（不入 ITEMS），字段口径与 storeItem 一致。 */
    private static FavItem favItemFromCandidate(Candidate cand) {
        cand.applyOwnMetaToUrls();
        LinkedHashSet<String> merged = new LinkedHashSet<String>();
        merged.addAll(cand.playUrls);
        merged.addAll(cand.urls);
        merged.addAll(cand.downloadUrls);
        FavItem item = new FavItem(cand.id, cand.title, merged);
        item.vid = cand.vid;
        item.playUrls = new LinkedHashSet<String>(cand.playUrls);
        item.downloadUrls =
                new LinkedHashSet<String>(cand.downloadUrls);
        for (Map.Entry<String, UrlMeta> e : cand.urlMeta.entrySet()) {
            item.urlMeta.put(e.getKey(), e.getValue().copy());
        }
        return item;
    }

    private static String shortTitle(String title) {
        if (title == null || title.trim().isEmpty()) return "无标题";
        String t = title.trim().replace("\n", " ");
        return t.length() > 20 ? t.substring(0, 20) + "…" : t;
    }

    // ---------------- 下载 ----------------

    /** 下载全部（面板按钮）：已收集里未完成的都下，遵循去水印开关。 */
    private static void startDownloads(boolean firstOnly) {
        List<FavItem> all = sortedItems();
        if (all.isEmpty()) {
            toast("还没有收集到视频。先点「开始收集」，进收藏夹往下刷，"
                    + "等数字涨起来再下载");
            return;
        }
        List<FavItem> targets = new ArrayList<FavItem>();
        if (firstOnly) {
            targets.add(all.get(0));
        } else {
            for (FavItem it : all) {
                if (!it.done) targets.add(it);
            }
        }
        if (targets.isEmpty()) {
            toast("收集到的 " + all.size() + " 条都已经下载完了");
            return;
        }
        startDownloadTargets(targets, firstOnly ? "测试第一条" : "全部");
    }

    /** 下载全部与下载选中共用调度：并发5、间隔100ms、存 Download/抖音收藏。 */
    private static void startDownloadTargets(List<FavItem> targetsIn,
                                             String label) {
        try {
            // v1.9 下载前按 id+vid 双重去重，同 vid 只下第一条
            final List<FavItem> targets = new ArrayList<FavItem>();
            if (targetsIn != null) {
                Set<String> seenIds = new LinkedHashSet<String>();
                Set<String> seenVids = new LinkedHashSet<String>();
                int dupRemoved = 0;
                for (FavItem it : targetsIn) {
                    if (!seenIds.add(it.id)
                            || (it.vid != null
                                    && !seenVids.add(it.vid))) {
                        dupRemoved++;
                        continue;
                    }
                    targets.add(it);
                }
                if (dupRemoved > 0) {
                    diagDupVid.addAndGet(dupRemoved);
                    log("下载去重: 移除同id/vid重复 " + dupRemoved + " 条");
                }
            }
            if (targets.isEmpty()) {
                toast("没有要下载的条目");
                return;
            }
            if (dlRemaining.get() > 0) {
                toast("正在下载中，等这一批下完再点");
                return;
            }
            dlDone.set(0);
            dlNoWatermark.set(0);
            dlWatermark.set(0);
            dlFail.set(0);
            dlSkip.set(0);
            firstDlFailReason = "";
            dlRemaining.set(targets.size());
            dlTotalTargets.set(targets.size());
            dlBytes.set(0);
            dlStartAt.set(System.currentTimeMillis());
            toast("开始下载" + label + " " + targets.size() + " 条到 Download/"
                    + SAVE_DIR_NAME + "（去水印优先"
                    + (noWatermarkFirst ? "开" : "关")
                    + "），建议连 WiFi 插电");
            log("startDownloadTargets label=" + label + " count="
                    + targets.size() + " noWatermarkFirst="
                    + noWatermarkFirst);
            updatePanel();

            // 调度线程：每约 500ms 启动一条，实际并发由 2 线程池控制
            new Thread(new Runnable() {
                @Override
                public void run() {
                    for (final FavItem item : targets) {
                        try {
                            DOWNLOAD_EXEC.execute(new Runnable() {
                                @Override
                                public void run() {
                                    downloadItem(item);
                                }
                            });
                            Thread.sleep(100L); // v1.7 调度间隔 500->100ms
                        } catch (Throwable t) {
                            lastError = "调度下载: " + t;
                            log("dispatch error", t);
                        }
                    }
                }
            }, "DouyinFavDispatch").start();
        } catch (Throwable t) {
            lastError = "启动下载: " + t;
            log("startDownloadTargets error", t);
        }
    }

    private static void appendAttempt(FavItem item, UrlTry urlTry,
                                      int profile, String result) {
        try {
            String host = "?";
            try {
                String h = new URL(urlTry.url).getHost();
                if (h != null) host = h;
            } catch (Throwable ignored) {
            }
            synchronized (item.attemptLog) {
                item.attemptLog.append("     [").append(urlTry.kind)
                        .append("] host=").append(host)
                        .append(" profile=").append(profile)
                        .append(" ").append(result).append("\n");
            }
            log("download attempt id=" + item.id + " kind=" + urlTry.kind
                    + " host=" + host + " profile=" + profile
                    + " " + result);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 是否已有无水印候选（v1.8 按来源判定）：play_addr 来源地址
     * 或 vid（可构造播放端点）。download_addr 直链不含 playwm
     * 也不算无水印候选，内容带水印（用户实测误判）。
     */
    private static boolean hasCleanCandidate(FavItem item) {
        if (item.vid != null) return true;
        synchronized (item) {
            for (String u : item.playUrls) {
                if (!u.contains("playwm")) return true;
            }
            return false;
        }
    }

    private static void downloadItem(FavItem item) {
        try {
            Activity a = currentActivityRef.get();
            Context ctx = a != null ? a.getApplicationContext() : null;
            if (ctx == null) {
                throw new IOException("拿不到 Context，请回到抖音页面再点下载");
            }
            if (item.vid != null && DOWNLOADED_VIDS.contains(item.vid)) {
                item.done = true;
                item.failed = false;
                dlSkip.incrementAndGet();
                diagDupVid.incrementAndGet();
                return;
            }
            if (alreadyExists(ctx, item.id)) {
                item.done = true;
                item.failed = false;
                if (item.vid != null) DOWNLOADED_VIDS.add(item.vid);
                dlSkip.incrementAndGet();
                return;
            }
            synchronized (item.attemptLog) {
                item.attemptLog.setLength(0);
            }
            List<UrlTry> urls = orderedUrlTries(item);
            // id-only 条目补地址；只有带水印来源地址（download_addr/
            // playwm/未知）且没 vid/play_addr 时也补，补 vid/
            // play_addr 才能走无水印端点（v1.8 按来源判定）
            boolean needResolve = urls.isEmpty()
                    || (noWatermarkFirst && !hasCleanCandidate(item));
            if (needResolve) {
                if (resolveUrlsViaDetail(item)) {
                    urls = orderedUrlTries(item);
                }
            }
            if (urls.isEmpty()) {
                item.failed = true;
                dlFail.incrementAndGet();
                lastError = "无地址且补地址失败 " + lastResolveInfo;
                if (firstDlFailReason.isEmpty()) {
                    firstDlFailReason = "无播放地址，补地址失败："
                            + lastResolveInfo;
                }
                return;
            }
            String lastReason = "";
            // 每条地址试两种请求头：浏览器 UA+Referer、抖音 App UA 无 Referer
            for (UrlTry urlTry : urls) {
                String url = urlTry.url;
                for (int profile = 0; profile < 2; profile++) {
                    try {
                        String info = saveVideo(ctx, item, url, profile);
                        appendAttempt(item, urlTry, profile,
                                "成功 [" + urlTry.metaDesc() + "] "
                                        + info);
                        item.done = true;
                        item.failed = false;
                        if (item.vid != null) {
                            DOWNLOADED_VIDS.add(item.vid);
                        }
                        item.downloadedKind = urlTry.watermark
                                ? "带水印" : "无水印";
                        item.finalMetaDesc = urlTry.metaDesc();
                        dlDone.incrementAndGet();
                        if (urlTry.watermark) {
                            dlWatermark.incrementAndGet();
                        } else {
                            dlNoWatermark.incrementAndGet();
                        }
                        log("download ok id=" + item.id + " kind="
                                + item.downloadedKind);
                        return;
                    } catch (Exception e) {
                        appendAttempt(item, urlTry, profile,
                                "失败 " + failReason(url, e));
                        lastReason = failReason(url, e);
                        lastError = "下载失败 " + lastReason;
                        if (firstDlFailReason.isEmpty()) {
                            firstDlFailReason = lastReason;
                        }
                        // 只记 host 和状态/异常，不打完整签名 URL
                        log("download failed id=" + item.id + " "
                                + lastReason + " profile=" + profile);
                    }
                }
            }
            item.failed = true;
            dlFail.incrementAndGet();
            if (!lastReason.isEmpty()) {
                lastError = "下载失败 " + lastReason;
            }
        } catch (Throwable t) {
            item.failed = true;
            dlFail.incrementAndGet();
            lastError = "下载异常 " + item.id + ": " + t;
            log("downloadItem error", t);
        } finally {
            int left = dlRemaining.decrementAndGet();
            updatePanel();
            if (left <= 0) {
                String msg = "下载结束：完成" + dlDone.get()
                        + "（无水印" + dlNoWatermark.get()
                        + "，带水印" + dlWatermark.get() + "）"
                        + "，失败" + dlFail.get()
                        + "，跳过" + dlSkip.get();
                if (dlWatermark.get() > 0) {
                    msg += "\n带水印的是无水印地址下不了、兜底成功的";
                }
                lastDownloadSummary = msg.replace("\n", "；");
                if (dlFail.get() > 0 && !firstDlFailReason.isEmpty()) {
                    msg += "\n第一条失败原因：" + firstDlFailReason;
                }
                msg += "\n失败的再点一次下载会自动重试，长按面板看诊断";
                toast(msg);
                updatePanel();
            }
        }
    }

    /**
     * 给 id-only 条目补播放地址：在抖音进程内用 CookieManager 取
     * douyin.com 的 Cookie（只用不记录、不外传），带 App UA 请求
     * aweme detail 接口，解析响应里的 play_addr/download_addr。
     * 不伪造签名：接口若要签名会直接失败，把 HTTP 码/返回类型/
     * Cookie 有无记进诊断，供下一版决定是否改自动点开视频页收集。
     */
    private static boolean resolveUrlsViaDetail(FavItem item) {
        String cookie = null;
        try {
            cookie = CookieManager.getInstance()
                    .getCookie("https://www.douyin.com");
        } catch (Throwable ignored) {
        }
        boolean hasCookie = cookie != null && !cookie.isEmpty();
        String[] endpoints = new String[]{
                "https://www.douyin.com/aweme/v1/web/aweme/detail/?aweme_id="
                        + item.id,
                "https://www.iesdouyin.com/web/api/v2/aweme/iteminfo/?item_ids="
                        + item.id
        };
        String lastInfo = "";
        for (String ep : endpoints) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(ep).openConnection();
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(15000);
                conn.setRequestProperty("User-Agent", UA_APP);
                conn.setRequestProperty("Referer",
                        "https://www.douyin.com/video/" + item.id);
                conn.setRequestProperty("Accept", "application/json");
                if (hasCookie) {
                    conn.setRequestProperty("Cookie", cookie);
                }
                int code = conn.getResponseCode();
                String type = conn.getContentType();
                String host = new URL(ep).getHost();
                if (code != 200) {
                    lastInfo = host + " HTTP" + code + " "
                            + (type == null ? "" : type)
                            + " cookie=" + (hasCookie ? "有" : "无");
                    continue;
                }
                String body = readBody(conn.getInputStream(), 2 * 1024 * 1024);
                Candidate cand = new Candidate();
                try {
                    JSONObject jo = new JSONObject(body);
                    scanObject(jo, 0, cand, new ScanCtx(), null);
                } catch (Throwable t) {
                    lastInfo = host + " HTTP200 返回非JSON "
                            + (type == null ? "" : type)
                            + " cookie=" + (hasCookie ? "有" : "无");
                    continue;
                }
                if (!cand.urls.isEmpty() || cand.vid != null) {
                    LinkedHashSet<String> merged =
                            new LinkedHashSet<String>();
                    merged.addAll(cand.playUrls);
                    merged.addAll(cand.urls);
                    merged.addAll(cand.downloadUrls);
                    synchronized (item) {
                        merged.addAll(item.urls);
                        item.urls = merged;
                        LinkedHashSet<String> play =
                                new LinkedHashSet<String>(cand.playUrls);
                        play.addAll(item.playUrls);
                        item.playUrls = play;
                        LinkedHashSet<String> dl =
                                new LinkedHashSet<String>(
                                        cand.downloadUrls);
                        dl.addAll(item.downloadUrls);
                        item.downloadUrls = dl;
                        if (cand.vid != null) item.vid = cand.vid;
                        cand.applyOwnMetaToUrls();
                        for (Map.Entry<String, UrlMeta> e
                                : cand.urlMeta.entrySet()) {
                            UrlMeta m = item.urlMeta.get(e.getKey());
                            if (m == null) {
                                item.urlMeta.put(e.getKey(),
                                        e.getValue().copy());
                            } else {
                                m.mergeFrom(e.getValue());
                            }
                        }
                    }
                    lastResolveInfo = host + " 补到" + cand.urls.size()
                            + "个地址(play " + cand.playUrls.size()
                            + "/download " + cand.downloadUrls.size()
                            + ") vid=" + (cand.vid == null ? "无" : "有")
                            + " cookie=" + (hasCookie ? "有" : "无");
                    log("补地址成功 id=" + item.id + " " + lastResolveInfo);
                    return true;
                }
                lastInfo = host + " HTTP200 无play_addr "
                        + (type == null ? "" : type)
                        + " cookie=" + (hasCookie ? "有" : "无");
            } catch (Exception e) {
                String m = e instanceof SocketTimeoutException
                        ? "超时" : e.getClass().getSimpleName();
                lastInfo = m + " cookie=" + (hasCookie ? "有" : "无");
            } finally {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) { }
                }
            }
        }
        lastResolveInfo = lastInfo;
        log("补地址失败 id=" + item.id + " " + lastInfo);
        return false;
    }

    private static String readBody(InputStream in, int maxBytes)
            throws Exception {
        try {
            java.io.ByteArrayOutputStream bos =
                    new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[32 * 1024];
            int n;
            int total = 0;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) break;
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), "UTF-8");
        } finally {
            try { in.close(); } catch (Throwable ignored) { }
        }
    }

    /** 一次下载尝试的地址、水印类型与来源分类（诊断用）。 */
    static final class UrlTry {
        final String url;
        final boolean watermark;
        final String kind;
        UrlMeta meta = new UrlMeta();
        int category = 9; // 地址类别顺序（越小越优先）

        UrlTry(String url, boolean watermark, String kind) {
            this.url = url;
            this.watermark = watermark;
            this.kind = kind;
        }

        String metaDesc() {
            return kind + " " + meta.desc();
        }
    }

    /**
     * 地址尝试顺序（v1.8 水印按来源分类，不按字符串）：
     * play_addr 来源=无水印候选；download_addr 来源=带水印
     * （无论 host/是否含 playwm，CDN 直链内容带水印，用户实测）；
     * vid 播放端点=无水印候选；playwm换play=无水印候选；
     * 原始 playwm=带水印；未知来源直链按带水印计（不假装无水印）。
     * 去水印开：①play_addr直链 ②vid播放端点(1080p→720p)
     * ③playwm换play ④未知来源直链 ⑤download_addr/原始playwm
     * 带水印兜底。绝不让 download_addr 排在 vid 端点前面。
     * 去水印关：原始地址原样顺序，但水印计数仍按来源判定。
     * 同一地址同时在 play/download 集合时，play 分类优先（去重）。
     */
    private static List<UrlTry> orderedUrlTries(FavItem item) {
        LinkedHashSet<String> all;
        LinkedHashSet<String> play;
        LinkedHashSet<String> download;
        String vid;
        Map<String, UrlMeta> metaSnap;
        synchronized (item) {
            all = new LinkedHashSet<String>(item.urls);
            play = new LinkedHashSet<String>(item.playUrls);
            download = new LinkedHashSet<String>(item.downloadUrls);
            vid = item.vid;
            metaSnap = new HashMap<String, UrlMeta>();
            for (Map.Entry<String, UrlMeta> e
                    : item.urlMeta.entrySet()) {
                metaSnap.put(e.getKey(), e.getValue().copy());
            }
        }
        // v1.9 排除音频单独流地址（黑屏只有声音的来源）
        java.util.Iterator<String> ait = all.iterator();
        while (ait.hasNext()) {
            String u = ait.next();
            UrlMeta m = metaSnap.get(u);
            if (isAudioUrl(u, null) || (m != null && m.audioOnly)) {
                ait.remove();
                play.remove(u);
                download.remove(u);
            }
        }
        if (vid == null) {
            for (String u : all) {
                vid = vidFromUrl(u);
                if (vid != null) break;
            }
            if (vid != null) item.vid = vid;
        }
        java.util.LinkedHashMap<String, UrlTry> tries =
                new java.util.LinkedHashMap<String, UrlTry>();
        if (noWatermarkFirst) {
            // ① play_addr 来源直链（无水印候选）
            for (String u : play) {
                if (!u.contains("playwm") && !tries.containsKey(u)) {
                    tries.put(u, new UrlTry(u, false,
                            "play_addr直链(无水印候选)"));
                }
            }
            // ② vid 播放端点（无水印候选）
            if (vid != null) {
                String[] ratios = new String[]{"1080p", "720p"};
                for (String ratio : ratios) {
                    String ep = "https://aweme.snssdk.com/aweme/v1/play/"
                            + "?video_id=" + vid + "&ratio=" + ratio
                            + "&line=0";
                    if (!tries.containsKey(ep)) {
                        tries.put(ep, new UrlTry(ep, false,
                                "vid播放端点" + ratio + "(无水印候选)"));
                    }
                }
            }
            // ③ playwm 换 play（无水印候选）
            for (String u : all) {
                if (u.contains("playwm")) {
                    String replaced = u.replace("playwm", "play");
                    if (!tries.containsKey(replaced)) {
                        tries.put(replaced, new UrlTry(replaced, false,
                                "playwm换play(无水印候选)"));
                    }
                }
            }
            // ④ 未知来源直链（按带水印计，不假装无水印）
            for (String u : all) {
                if (!u.contains("playwm") && !play.contains(u)
                        && !download.contains(u)
                        && !tries.containsKey(u)) {
                    tries.put(u, new UrlTry(u, true,
                            "未知来源直链(按带水印计)"));
                }
            }
            // ⑤ download_addr 来源（带水印，无论是否含 playwm）兜底
            for (String u : download) {
                if (!tries.containsKey(u)) {
                    tries.put(u, new UrlTry(u, true,
                            "download_addr直链(带水印)"));
                }
            }
            // ⑥ 原始 playwm 兜底
            for (String u : all) {
                if (u.contains("playwm") && !tries.containsKey(u)) {
                    tries.put(u, new UrlTry(u, true,
                            "原始playwm兜底(带水印)"));
                }
            }
        } else {
            for (String u : all) {
                if (tries.containsKey(u)) continue;
                boolean wm;
                String kind;
                if (download.contains(u)) {
                    wm = true;
                    kind = "download_addr直链(带水印)";
                } else if (u.contains("playwm")) {
                    wm = true;
                    kind = "原始playwm(带水印)";
                } else if (play.contains(u)) {
                    wm = false;
                    kind = "play_addr直链(无水印候选)";
                } else {
                    wm = true;
                    kind = "未知来源直链(按带水印计)";
                }
                tries.put(u, new UrlTry(u, wm, kind));
            }
            for (String u : all) {
                if (u.contains("playwm")) {
                    String replaced = u.replace("playwm", "play");
                    if (!tries.containsKey(replaced)) {
                        tries.put(replaced, new UrlTry(replaced, false,
                                "playwm换play(无水印候选)"));
                    }
                }
            }
        }
        List<UrlTry> result = new ArrayList<UrlTry>(tries.values());
        for (UrlTry t : result) {
            UrlMeta m = metaSnap.get(t.url);
            if (m != null) t.meta = m;
            if (t.kind.startsWith("play_addr")) t.category = 0;
            else if (t.kind.startsWith("vid播放端点1080")) t.category = 1;
            else if (t.kind.startsWith("vid播放端点")) t.category = 2;
            else if (t.kind.startsWith("playwm换play")) t.category = 3;
            else if (t.kind.startsWith("未知来源")) t.category = 4;
            else if (t.kind.startsWith("download_addr")) t.category = 5;
            else t.category = 6;
        }
        // v1.9 排序：去水印开时无水印组在前；组内 H.264 优先、
        // 未知次之、HEVC(bytevc)靠后（相册播放器常解不了 HEVC，
        // 黑屏只有声音）；同编码按分辨率(上限1080p)/码率降序；
        // 类别顺序作最后 tie-break。去水印关时只按编码/质量排，
        // 保证先下能播的。
        Collections.sort(result, new Comparator<UrlTry>() {
            @Override
            public int compare(UrlTry a, UrlTry b) {
                if (noWatermarkFirst && a.watermark != b.watermark) {
                    return a.watermark ? 1 : -1;
                }
                int cr = a.meta.codecRank() - b.meta.codecRank();
                if (cr != 0) return cr;
                long q = b.meta.qualityScore() - a.meta.qualityScore();
                if (q != 0) return q > 0 ? 1 : -1;
                return a.category - b.category;
            }
        });
        return result;
    }

    /** 失败原因短描述：只含 host 和状态/异常类型，不含完整签名 URL。 */
    private static String failReason(String url, Exception e) {
        String host = "?";
        try {
            String h = new URL(url).getHost();
            if (h != null) host = h;
        } catch (Throwable ignored) {
        }
        String msg;
        if (e instanceof SocketTimeoutException) {
            msg = "超时";
        } else if (e.getMessage() != null && !e.getMessage().isEmpty()) {
            msg = e.getMessage();
        } else {
            msg = e.getClass().getSimpleName();
        }
        if (msg.length() > 60) msg = msg.substring(0, 60);
        return host + " " + msg;
    }

    /** MediaStore 本身失败（插入/打开流），与下载请求失败区分开。 */
    private static final class MediaStoreException extends IOException {
        MediaStoreException(String m) { super(m); }
    }

    private static String fileNameOf(FavItem item) {
        String title = item.title == null ? "" : item.title;
        title = title.replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]", " ").trim();
        title = title.replaceAll("\\s+", " ");
        if (title.length() > 40) title = title.substring(0, 40).trim();
        if (title.isEmpty()) title = "收藏视频";
        return item.id + "_" + title + ".mp4";
    }

    private static boolean alreadyExists(Context ctx, String id) {
        // 先查 MediaStore Downloads（Android 10+）
        if (Build.VERSION.SDK_INT >= 29) {
            Cursor c = null;
            try {
                Uri uri = Uri.parse("content://media/external/downloads");
                c = ctx.getContentResolver().query(uri,
                        new String[]{MediaStore.MediaColumns.DISPLAY_NAME},
                        MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?",
                        new String[]{id + "\\_%"},
                        null);
                if (c != null && c.moveToFirst()) return true;
            } catch (Throwable ignored) {
            } finally {
                if (c != null) {
                    try { c.close(); } catch (Throwable ignored) { }
                }
            }
        }
        // 再查外部存储目录（回退路径下过的文件）
        try {
            File dir = fallbackDir();
            if (dir != null && dir.isDirectory()) {
                File[] files = dir.listFiles();
                if (files != null) {
                    for (File f : files) {
                        if (f.getName().startsWith(id + "_")
                                && f.getName().endsWith(".mp4")
                                && f.length() > 0) {
                            return true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static File fallbackDir() {
        try {
            File base = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS);
            return new File(base, SAVE_DIR_NAME);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * v1.9 下载先落临时文件，校验含视频轨后才写入目标位置。
     * 只有音频轨（黑屏只有声音）判定失败、删临时文件，
     * 上层自动换下一个地址重试，不计入成功。
     */
    private static String saveVideo(Context ctx, FavItem item, String url,
                                  int profile) throws Exception {
        String fileName = fileNameOf(item);
        File tmp = null;
        try {
            File tmpDir = null;
            try { tmpDir = ctx.getExternalCacheDir(); } catch (Throwable ignored) { }
            if (tmpDir == null) {
                try { tmpDir = ctx.getCacheDir(); } catch (Throwable ignored) { }
            }
            if (tmpDir == null) tmpDir = fallbackDir();
            if (tmpDir == null) throw new IOException("拿不到临时目录");
            if (!tmpDir.exists()) tmpDir.mkdirs();
            tmp = File.createTempFile("dyfav_dl_", ".mp4", tmpDir);
            String info;
            OutputStream out = new FileOutputStream(tmp);
            try {
                info = downloadTo(url, out, profile);
            } finally {
                out.close();
            }
            if (tmp.length() <= 0) {
                throw new IOException("下载到的文件是空的");
            }
            String trackInfo = validateMp4VideoTrack(tmp);
            info = info + " 视频轨校验=" + trackInfo;
            // 校验通过才写入正式位置
            if (Build.VERSION.SDK_INT >= 29) {
                try {
                    copyToMediaStore(ctx, fileName, tmp);
                    return info;
                } catch (MediaStoreException e) {
                    log("MediaStore failed, fallback to file: "
                            + e.getMessage());
                }
            }
            copyToFallbackFile(fileName, tmp);
            return info;
        } finally {
            if (tmp != null) {
                try { tmp.delete(); } catch (Throwable ignored) { }
            }
        }
    }

    private static void copyToMediaStore(Context ctx, String fileName,
                                         File src) throws Exception {
        ContentResolver cr = ctx.getContentResolver();
        Uri collection = Uri.parse("content://media/external/downloads");
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/" + SAVE_DIR_NAME);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri row = cr.insert(collection, values);
        if (row == null) throw new MediaStoreException("MediaStore 插入失败");
        try {
            OutputStream out = cr.openOutputStream(row);
            if (out == null) throw new MediaStoreException("打不开输出流");
            try {
                copyFile(src, out);
            } finally {
                out.close();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(row, done, null, null);
        } catch (MediaStoreException e) {
            try { cr.delete(row, null, null); } catch (Throwable ignored) { }
            throw e;
        } catch (Exception e) {
            try { cr.delete(row, null, null); } catch (Throwable ignored) { }
            throw new MediaStoreException("写入MediaStore失败: "
                    + e.getMessage());
        }
    }

    private static void copyToFallbackFile(String fileName, File src)
            throws Exception {
        File dir = fallbackDir();
        if (dir == null) throw new IOException("拿不到 Download 目录");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("创建目录失败: " + dir);
        }
        File dst = new File(dir, fileName);
        OutputStream out = new FileOutputStream(dst);
        try {
            copyFile(src, out);
        } finally {
            out.close();
        }
        if (dst.length() != src.length()) {
            try { dst.delete(); } catch (Throwable ignored) { }
            throw new IOException("写入文件大小不对");
        }
    }

    private static void copyFile(File src, OutputStream out)
            throws Exception {
        InputStream in = new FileInputStream(src);
        try {
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            out.flush();
        } finally {
            try { in.close(); } catch (Throwable ignored) { }
        }
    }

    /**
     * MP4 视频轨校验：解析顶层 box 找 moov，扫描 moov 内
     * hdlr handler_type。有 vide 才算视频；只有 soun（音频轨）
     * 或无 vide 一律抛错，上层删文件换地址重试。
     * 同时识别 avc1/hev1/hvc1 编码 fourcc 记入诊断。
     */
    private static String validateMp4VideoTrack(File f) throws Exception {
        RandomAccessFile raf = new RandomAccessFile(f, "r");
        try {
            long len = raf.length();
            long offset = 0;
            byte[] header = new byte[16];
            while (offset + 8 <= len) {
                raf.seek(offset);
                raf.readFully(header, 0, 8);
                long size = ((header[0] & 0xFFL) << 24)
                        | ((header[1] & 0xFFL) << 16)
                        | ((header[2] & 0xFFL) << 8)
                        | (header[3] & 0xFFL);
                String type = new String(header, 4, 4, "US-ASCII");
                long headerSize = 8;
                if (size == 1) {
                    raf.readFully(header, 8, 8);
                    size = 0;
                    for (int i = 8; i < 16; i++) {
                        size = (size << 8) | (header[i] & 0xFFL);
                    }
                    headerSize = 16;
                } else if (size == 0) {
                    size = len - offset;
                }
                if (size < headerSize) break;
                if ("moov".equals(type)) {
                    long moovLen = Math.min(size - headerSize,
                            32L * 1024 * 1024);
                    byte[] moov = new byte[(int) moovLen];
                    raf.seek(offset + headerSize);
                    raf.readFully(moov);
                    boolean hasVide = false;
                    boolean hasSoun = false;
                    for (int i = 0; i + 16 <= moov.length; i++) {
                        if (moov[i] == 'h' && moov[i + 1] == 'd'
                                && moov[i + 2] == 'l'
                                && moov[i + 3] == 'r') {
                            // i 指向 'hdlr' 类型字段，其后
                            // version/flags(4)+pre_defined(4)，
                            // handler_type 在 i+12
                            String handler = new String(moov, i + 12, 4,
                                    "US-ASCII");
                            if ("vide".equals(handler)) hasVide = true;
                            if ("soun".equals(handler)) hasSoun = true;
                        }
                    }
                    String codec = "未知";
                    String moovText = new String(moov, "US-ASCII");
                    if (moovText.contains("avc1")) codec = "avc1(H264)";
                    else if (moovText.contains("hev1")
                            || moovText.contains("hvc1")) {
                        codec = "hev1/hvc1(HEVC)";
                    } else if (moovText.contains("mp4v")) {
                        codec = "mp4v";
                    }
                    if (hasVide) {
                        return "有vide轨 编码=" + codec;
                    }
                    throw new IOException(hasSoun
                            ? "只有音频轨(soun)无视频轨，判定失败换地址"
                            : "无视频轨(hdlr vide)，判定失败换地址");
                }
                offset += size;
            }
            throw new IOException("不是完整MP4(无moov)，判定失败换地址");
        } finally {
            try { raf.close(); } catch (Throwable ignored) { }
        }
    }

    /** 跟随重定向后的连接结果。 */
    static final class ConnResult {
        HttpURLConnection conn;
        String finalUrl;
        int redirects;
        int code;
    }

    private static void applyProfile(HttpURLConnection conn, int profile) {
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        if (profile == 1) {
            conn.setRequestProperty("User-Agent", UA_APP);
        } else {
            conn.setRequestProperty("User-Agent", UA_BROWSER);
            conn.setRequestProperty("Referer", "https://www.douyin.com/");
        }
        conn.setRequestProperty("Accept", "*/*");
    }

    /** 关闭响应流但不 disconnect，让连接回连接池复用（v1.7 提速）。 */
    private static void closeConnStreams(HttpURLConnection conn) {
        try {
            InputStream err = conn.getErrorStream();
            if (err != null) {
                try { err.close(); } catch (Throwable ignored) { }
                return;
            }
        } catch (Throwable ignored) {
        }
        try {
            InputStream in = conn.getInputStream();
            if (in != null) in.close();
        } catch (Throwable ignored) {
        }
    }

    private static ConnResult openFollow(String urlStr, int profile,
                                         String range) throws Exception {
        String current = urlStr;
        for (int hop = 0; hop <= 5; hop++) {
            HttpURLConnection conn =
                    (HttpURLConnection) new URL(current).openConnection();
            applyProfile(conn, profile);
            if (range != null) {
                conn.setRequestProperty("Range", range);
            }
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303
                    || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                closeConnStreams(conn);
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("重定向没有 Location HTTP" + code);
                }
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            ConnResult r = new ConnResult();
            r.conn = conn;
            r.finalUrl = current;
            r.redirects = hop;
            r.code = code;
            return r;
        }
        throw new IOException("重定向次数太多");
    }

    private static String hostOf(String url) {
        try {
            String h = new URL(url).getHost();
            return h == null ? "?" : h;
        } catch (Throwable t) {
            return "?";
        }
    }

    private static void checkVideoType(HttpURLConnection conn, int code,
                                       String finalUrl, int redirects)
            throws IOException {
        String type = conn.getContentType();
        if (type != null) {
            String t = type.toLowerCase();
            if (t.contains("mpegurl") || t.contains("dash+xml")) {
                closeConnStreams(conn);
                throw new IOException("流媒体地址(m3u8/dash)，暂不支持"
                        + " HTTP" + code + " type=" + type
                        + " finalHost=" + hostOf(finalUrl)
                        + " redirects=" + redirects);
            }
            if (t.startsWith("audio/")) {
                closeConnStreams(conn);
                throw new IOException("音频单独流(type=" + type
                        + ")，不是视频，换地址重试"
                        + " finalHost=" + hostOf(finalUrl));
            }
            // video/*、application/octet-stream 等放行；
            // 只有明确的网页/JSON 错误页才拒绝
            if (t.contains("text/html") || t.contains("application/json")
                    || t.contains("text/plain")) {
                closeConnStreams(conn);
                throw new IOException("返回的不是视频 HTTP" + code
                        + " type=" + type
                        + " finalHost=" + hostOf(finalUrl)
                        + " redirects=" + redirects
                        + "，地址可能过期");
            }
        }
    }

    private static long copyStream(InputStream in, OutputStream out)
            throws Exception {
        byte[] buf = new byte[256 * 1024]; // v1.7 缓冲 64KB -> 256KB
        long total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
            total += n;
            dlBytes.addAndGet(n);
            maybeUpdatePanelSpeed();
        }
        out.flush();
        return total;
    }

    /**
     * 手动跟随重定向下载，校验状态码和内容类型，避免把错误页存成 mp4。
     * profile 0 = 浏览器 UA + Referer；profile 1 = 抖音 App UA、无 Referer。
     * v1.7：大文件（>8MB 且支持 Range）4 路分片并行，合并校验大小，
     * 失败自动回退单路；连接正常读完关闭流复用，不再 disconnect。
     * 返回诊断信息串（HTTP码/类型/finalHost/重定向数/字节/单路或分片）。
     */
    private static String downloadTo(String urlStr, OutputStream out,
                                     int profile) throws Exception {
        String lower = urlStr.toLowerCase();
        if (lower.contains(".m3u8") || lower.contains(".mpd")) {
            throw new IOException("流媒体地址(m3u8/dash)，暂不支持");
        }
        ConnResult cr = openFollow(urlStr, profile, null);
        HttpURLConnection conn = cr.conn;
        if (cr.code != 200 && cr.code != 206) {
            String type = conn.getContentType();
            closeConnStreams(conn);
            throw new IOException("HTTP" + cr.code
                    + " type=" + (type == null ? "" : type)
                    + " finalHost=" + hostOf(cr.finalUrl)
                    + " redirects=" + cr.redirects);
        }
        checkVideoType(conn, cr.code, cr.finalUrl, cr.redirects);
        long len = -1;
        try {
            len = conn.getContentLengthLong();
        } catch (Throwable ignored) {
        }
        String acceptRanges = conn.getHeaderField("Accept-Ranges");
        boolean rangeOk = len > 8L * 1024 * 1024
                && acceptRanges != null
                && acceptRanges.toLowerCase().contains("bytes");
        String type = conn.getContentType();
        if (rangeOk) {
            // 先关掉探活连接（不 disconnect），分片全部成功并校验
            // 大小后才合并写入 out；分片失败时 out 仍是干净的，
            // 可安全回退单路重下，绝不把文件下坏
            closeConnStreams(conn);
            try {
                long total = rangeDownload(cr.finalUrl, len, out, profile);
                return "HTTP" + cr.code + " type="
                        + (type == null ? "" : type)
                        + " finalHost=" + hostOf(cr.finalUrl)
                        + " redirects=" + cr.redirects
                        + " bytes=" + total + " 4路分片";
            } catch (Exception e) {
                log("分片下载失败，回退单路: " + e.getMessage());
                cr = openFollow(urlStr, profile, null);
                conn = cr.conn;
                if (cr.code != 200 && cr.code != 206) {
                    closeConnStreams(conn);
                    throw new IOException("HTTP" + cr.code
                            + " finalHost=" + hostOf(cr.finalUrl)
                            + " redirects=" + cr.redirects
                            + "（分片失败后单路也失败）");
                }
                checkVideoType(conn, cr.code, cr.finalUrl, cr.redirects);
                type = conn.getContentType();
            }
        }
        InputStream in = conn.getInputStream();
        long total;
        try {
            total = copyStream(in, out);
        } finally {
            try { in.close(); } catch (Throwable ignored) { }
            // 不 disconnect：连接回池复用
        }
        if (total <= 0) throw new IOException("下载到的内容是空的");
        return "HTTP" + cr.code + " type=" + (type == null ? "" : type)
                + " finalHost=" + hostOf(cr.finalUrl)
                + " redirects=" + cr.redirects
                + " bytes=" + total + " 单路";
    }

    /** 4 路 Range 分片下载到临时文件，全部校验后合并写入 out。 */
    private static long rangeDownload(final String finalUrl, final long len,
                                      OutputStream out, final int profile)
            throws Exception {
        final int parts = 4;
        final long partSize = (len + parts - 1) / parts;
        final File[] partFiles = new File[parts];
        final String[] errors = new String[parts];
        CountDownLatch latch = new CountDownLatch(parts);
        try {
            for (int i = 0; i < parts; i++) {
                final int idx = i;
                final long start = idx * partSize;
                final long end = Math.min(len - 1, start + partSize - 1);
                partFiles[idx] = File.createTempFile(
                        "dyfav_part" + idx + "_", ".tmp");
                RANGE_EXEC.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            ConnResult cr = openFollow(finalUrl, profile,
                                    "bytes=" + start + "-" + end);
                            if (cr.code != 206) {
                                closeConnStreams(cr.conn);
                                throw new IOException("Range返回HTTP"
                                        + cr.code + "（不是206）");
                            }
                            InputStream in = cr.conn.getInputStream();
                            OutputStream fos =
                                    new FileOutputStream(partFiles[idx]);
                            long got;
                            try {
                                got = copyStream(in, fos);
                            } finally {
                                try { fos.close(); }
                                catch (Throwable ignored) { }
                                try { in.close(); }
                                catch (Throwable ignored) { }
                            }
                            long expect = end - start + 1;
                            if (got != expect
                                    || partFiles[idx].length() != expect) {
                                throw new IOException("分片" + idx
                                        + "大小不对 got=" + got
                                        + " expect=" + expect);
                            }
                        } catch (Exception e) {
                            errors[idx] = e.getMessage() == null
                                    ? e.getClass().getSimpleName()
                                    : e.getMessage();
                        } finally {
                            latch.countDown();
                        }
                    }
                });
            }
            if (!latch.await(180, TimeUnit.SECONDS)) {
                throw new IOException("分片下载超时");
            }
            for (int i = 0; i < parts; i++) {
                if (errors[i] != null) {
                    throw new IOException("分片" + i + "失败: "
                            + errors[i]);
                }
            }
            long total = 0;
            byte[] buf = new byte[256 * 1024];
            for (int i = 0; i < parts; i++) {
                InputStream in = new java.io.FileInputStream(partFiles[i]);
                try {
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                        total += n;
                    }
                } finally {
                    try { in.close(); } catch (Throwable ignored) { }
                }
            }
            out.flush();
            if (total != len) {
                throw new IOException("合并大小不对 total=" + total
                        + " len=" + len);
            }
            return total;
        } finally {
            for (File f : partFiles) {
                if (f != null) {
                    try { f.delete(); } catch (Throwable ignored) { }
                }
            }
        }
    }
}
