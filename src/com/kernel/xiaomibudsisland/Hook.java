package com.kernel.xiaomibudsisland;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.drawable.AnimationDrawable;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.ImageView;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class Hook implements IXposedHookLoadPackage {

    private static final String TAG = "IslandAlpha ";
    private static final String TARGET = "miui.systemui.widget.TextureVideoView";
    private static final int CACHE_LIMIT = 6;
    private static final int MAX_FRAMES = 90;
    private static final int BATCH = 12;
    // 解码预算：超过就用手上已有的帧，别让后台线程无限跑
    private static final long DECODE_BUDGET_MS = 8000L;
    // 解码失败后冷静期，避免每次可见性变化都重试一遍
    private static final long FAIL_BACKOFF_MS = 60000L;

    private static final float[] LUMA = new float[]{
            1f, 0f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f, 0f,
            0.299f, 0.587f, 0.114f, 0f, 0f
    };

    // 只在主线程读写
    private static final Map<View, ImageView> OVERLAYS = new WeakHashMap<View, ImageView>();
    private static final Map<View, Boolean> WANTED = new WeakHashMap<View, Boolean>();

    // CACHE / DECODING / FAILED_AT / WAITERS 都由 LOCK 保护
    private static final Object LOCK = new Object();
    private static final LinkedHashMap<String, Frames> CACHE =
            new LinkedHashMap<String, Frames>(8, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Frames> eldest) {
                    return size() > CACHE_LIMIT;
                }
            };
    private static final Set<String> DECODING = new HashSet<String>();
    private static final Map<String, Long> FAILED_AT = new HashMap<String, Long>();
    // 同一段素材被多个 view 要的时候，解完一起挂
    private static final Map<String, ArrayList<View>> WAITERS = new HashMap<String, ArrayList<View>>();

    private static Method PAUSE;
    private static final Map<Class<?>, Constructor<?>> LP_CTORS = new HashMap<Class<?>, Constructor<?>>();

    private static final ExecutorService DECODER = Executors.newSingleThreadExecutor(new ThreadFactory() {
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "IslandAlpha-decode");
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        }
    });

    static final class Frames {
        final ArrayList<Bitmap> list;
        final int delay;
        final boolean complete;

        Frames(ArrayList<Bitmap> list, int delay, boolean complete) {
            this.list = list;
            this.delay = delay;
            this.complete = complete;
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (lp == null || !"com.android.systemui".equals(lp.packageName)) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(View.class, "onVisibilityAggregated", boolean.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    final View v = (View) param.thisObject;
                    if (v == null) return;
                    try {
                        if (!TARGET.equals(v.getClass().getName())) return;
                        Object vis = param.args[0];
                        final boolean visible = vis instanceof Boolean && (Boolean) vis;
                        synchronized (WANTED) {
                            WANTED.put(v, visible);
                        }
                        v.post(new Runnable() {
                            public void run() {
                                try {
                                    if (visible) {
                                        handle(v);
                                    } else {
                                        hide(v);
                                    }
                                } catch (Throwable t) {
                                    XposedBridge.log(TAG + "post failed: " + t);
                                }
                            }
                        });
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "cb failed: " + t);
                    }
                }
            });
            XposedBridge.log(TAG + "hooked View.onVisibilityAggregated (v4, async decode)");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook failed: " + t);
        }
    }

    private static boolean isTarget(Uri uri) {
        String s = uri.toString();
        return s.contains("xiaomi.bluetooth") || s.contains("ldi_") || s.contains("tws_earphone");
    }

    private static void hide(View v) {
        ImageView iv = OVERLAYS.remove(v);
        if (iv != null) detach(iv);
        restore(v);
    }

    private static void restore(View v) {
        try {
            if (v.getAlpha() != 1f) v.setAlpha(1f);
        } catch (Throwable ignored) {
        }
    }

    private static void detach(ImageView iv) {
        Drawable d = iv.getDrawable();
        if (d instanceof AnimationDrawable) {
            try {
                ((AnimationDrawable) d).stop();
            } catch (Throwable ignored) {
            }
        }
        try {
            iv.setImageDrawable(null);
        } catch (Throwable ignored) {
        }
        ViewParent p = iv.getParent();
        if (p instanceof ViewGroup) {
            try {
                ((ViewGroup) p).removeView(iv);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 主线程入口。只做判断和挂载，解码全在后台线程。
     */
    private static void handle(View v) {
        synchronized (WANTED) {
            Boolean w = WANTED.get(v);
            if (w != null && !w.booleanValue()) {
                hide(v);
                return;
            }
        }
        if (!isAttached(v)) {
            restore(v);
            return;
        }
        Object u;
        try {
            u = XposedHelpers.getObjectField(v, "mUri");
        } catch (Throwable t) {
            u = null;
        }
        if (!(u instanceof Uri)) {
            restore(v);
            return;
        }
        Uri uri = (Uri) u;
        if (!isTarget(uri)) {
            restore(v);
            return;
        }
        ViewParent p = v.getParent();
        if (!(p instanceof ViewGroup)) {
            restore(v);
            return;
        }
        ViewGroup parent = (ViewGroup) p;
        Integer slot = indexOf(parent, v);
        if (slot == null) {
            restore(v);
            return;
        }
        String key = uri.toString();

        ImageView iv = OVERLAYS.get(v);
        if (iv != null && key.equals(iv.getTag())) {
            if (iv.getParent() != parent) {
                // 被 reparent 过，旧位置的覆盖层已经没意义
                detach(iv);
                OVERLAYS.remove(v);
                iv = null;
            } else {
                iv.setVisibility(View.VISIBLE);
                Drawable d = iv.getDrawable();
                if (d instanceof AnimationDrawable) {
                    try {
                        if (!((AnimationDrawable) d).isRunning()) ((AnimationDrawable) d).start();
                    } catch (Throwable ignored) {
                    }
                }
                pin(v);
                return;
            }
        }

        Frames frames;
        synchronized (LOCK) {
            frames = CACHE.get(key);
        }
        if (frames != null) {
            build(v, parent, slot.intValue(), key, frames);
            return;
        }
        schedule(v, uri, key);
    }

    private static boolean isAttached(View v) {
        try {
            return v.isAttachedToWindow();
        } catch (Throwable t) {
            return true;
        }
    }

    private static Integer indexOf(ViewGroup parent, View v) {
        try {
            int i = parent.indexOfChild(v);
            return i < 0 ? null : Integer.valueOf(i);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 把解码排到后台线程。同一段素材只解一次；失败过的素材一分钟内不再重试。
     */
    private static void schedule(final View v, final Uri uri, final String key) {
        final Context ctx = v.getContext();
        synchronized (LOCK) {
            if (CACHE.containsKey(key)) return;
            if (DECODING.contains(key)) {
                ArrayList<View> waiters = WAITERS.get(key);
                if (waiters == null) {
                    waiters = new ArrayList<View>(2);
                    WAITERS.put(key, waiters);
                }
                if (!waiters.contains(v) && waiters.size() < 8) waiters.add(v);
                return;
            }
            Long bad = FAILED_AT.get(key);
            if (bad != null && System.currentTimeMillis() - bad.longValue() < FAIL_BACKOFF_MS) return;
            DECODING.add(key);
        }
        DECODER.execute(new Runnable() {
            public void run() {
                Frames decoded = null;
                try {
                    decoded = decode(ctx, uri);
                } catch (Throwable t) {
                    XposedBridge.log(TAG + "decode crashed: " + t);
                }
                ArrayList<View> waiters;
                synchronized (LOCK) {
                    DECODING.remove(key);
                    waiters = WAITERS.remove(key);
                    if (decoded != null) {
                        FAILED_AT.remove(key);
                        if (decoded.complete) CACHE.put(key, decoded);
                        else XposedBridge.log(TAG + "partial clip, not cached: " + key);
                    } else {
                        FAILED_AT.put(key, System.currentTimeMillis());
                    }
                }
                if (decoded == null) {
                    for (int i = 0; waiters != null && i < waiters.size(); i++) restore(waiters.get(i));
                    return;
                }
                post(v);
                for (int i = 0; waiters != null && i < waiters.size(); i++) {
                    View w = waiters.get(i);
                    if (w != v) post(w);
                }
            }
        });
    }

    private static void post(final View v) {
        if (!isAttached(v)) return;
        v.post(new Runnable() {
            public void run() {
                try {
                    handle(v);
                } catch (Throwable t) {
                    XposedBridge.log(TAG + "attach failed: " + t);
                }
            }
        });
    }

    private static Frames decode(Context ctx, Uri uri) {
        long t0 = System.currentTimeMillis();
        MediaMetadataRetriever mm = new MediaMetadataRetriever();
        ArrayList<Bitmap> frames = new ArrayList<Bitmap>(48);
        long dur = 0L;
        int expected = 0;
        try {
            mm.setDataSource(ctx, uri);
            String d = mm.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (d != null) {
                try {
                    dur = Long.parseLong(d.trim());
                } catch (NumberFormatException ignored) {
                }
            }
            String fc = mm.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT);
            if (fc != null) {
                try {
                    expected = Integer.parseInt(fc.trim());
                } catch (NumberFormatException ignored) {
                }
            }
            int i = 0;
            while (i < MAX_FRAMES && System.currentTimeMillis() - t0 < DECODE_BUDGET_MS) {
                int n = Math.min(BATCH, MAX_FRAMES - i);
                List<Bitmap> chunk = null;
                try {
                    chunk = mm.getFramesAtIndex(i, n);
                } catch (Throwable ignored) {
                    chunk = null;
                }
                if (chunk != null && !chunk.isEmpty()) {
                    frames.addAll(chunk);
                    i += chunk.size();
                    continue;
                }
                Bitmap b;
                try {
                    b = mm.getFrameAtIndex(i);
                } catch (Throwable t) {
                    break;
                }
                if (b == null) break;
                frames.add(b);
                i++;
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "decode failed: " + t);
            frames.clear();
        } finally {
            try {
                mm.release();
            } catch (Throwable ignored) {
            }
        }
        if (frames.isEmpty()) return null;
        int total = expected > 0 ? expected : frames.size();
        int delay = (int) Math.max(20L, (dur > 0 ? dur : 1000L) / total);
        boolean complete = expected <= 0 || frames.size() >= expected;
        XposedBridge.log(TAG + "decoded " + frames.size() + "/" + total + " frames in "
                + (System.currentTimeMillis() - t0) + "ms, " + uri);
        return new Frames(frames, delay, complete);
    }

    private static void build(View v, ViewGroup parent, int slot, String key, Frames frames) {
        ImageView iv = OVERLAYS.get(v);
        if (iv != null && key.equals(iv.getTag()) && iv.getParent() == parent) {
            pin(v);
            return;
        }
        if (iv != null) detach(iv);

        Context ctx = v.getContext();
        AnimationDrawable ad = new AnimationDrawable();
        ColorMatrixColorFilter filter = new ColorMatrixColorFilter(LUMA);
        for (int i = 0; i < frames.list.size(); i++) {
            // 滤镜要设在每一帧上：AnimationDrawable 是容器，draw 时只画当前子帧，
            // 容器自己的 colorFilter 到不了像素
            BitmapDrawable bd = new BitmapDrawable(ctx.getResources(), frames.list.get(i));
            bd.setColorFilter(filter);
            ad.addFrame(bd, frames.delay);
        }
        ad.setOneShot(false);

        iv = new ImageView(ctx);
        iv.setTag(key);
        iv.setScaleType(ImageView.ScaleType.FIT_XY);
        iv.setImageDrawable(ad);
        try {
            parent.addView(iv, slot + 1, cloneLp(v));
        } catch (Throwable t) {
            XposedBridge.log(TAG + "add failed: " + t);
            try {
                parent.addView(iv, new ViewGroup.LayoutParams(v.getWidth(), v.getHeight()));
            } catch (Throwable t2) {
                XposedBridge.log(TAG + "add fallback failed: " + t2);
                restore(v);
                return;
            }
        }
        OVERLAYS.put(v, iv);
        pin(v);
        final AnimationDrawable fad = ad;
        iv.post(new Runnable() {
            public void run() {
                try {
                    fad.start();
                } catch (Throwable ignored) {
                }
            }
        });
        XposedBridge.log(TAG + "overlay " + frames.list.size() + " frames, " + frames.delay + "ms, " + key);
    }

    private static ViewGroup.LayoutParams cloneLp(View v) {
        ViewGroup.LayoutParams src = v.getLayoutParams();
        if (src == null) return new ViewGroup.LayoutParams(v.getWidth(), v.getHeight());
        try {
            Class<?> c = src.getClass();
            Constructor<?> ctor;
            synchronized (LP_CTORS) {
                ctor = LP_CTORS.get(c);
                if (ctor == null) {
                    ctor = c.getConstructor(int.class, int.class);
                    LP_CTORS.put(c, ctor);
                }
            }
            return (ViewGroup.LayoutParams) ctor.newInstance(src.width, src.height);
        } catch (Throwable t) {
            return new ViewGroup.LayoutParams(src.width, src.height);
        }
    }

    private static void pin(View v) {
        try {
            if (v.getAlpha() != 0f) v.setAlpha(0f);
        } catch (Throwable ignored) {
        }
        try {
            Method m = PAUSE;
            if (m == null) {
                m = v.getClass().getMethod("pause");
                PAUSE = m;
            }
            m.invoke(v);
        } catch (Throwable ignored) {
        }
    }
}
