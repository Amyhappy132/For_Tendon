package com.example.tendonai.data;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.widget.ImageView;

import com.example.tendonai.R;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 科普内容仓库：云端拉取 → 本地 JSON 缓存 → strings.xml 内置兜底。
 *
 * <p>云端内容来自后端 GET /api/edu/content（MySQL edu_content 表），无需登录；
 * 断网、后端不可用或首次启动无缓存时，自动回落到与 strings.xml 一致的内置 8 条，
 * 保证科普页始终有内容可看。缓存每次全量覆盖，因此管理端下架/更新能及时生效。
 */
public final class EduContentRepository {
    private static final String PREF = "edu_content_cache";
    private static final String KEY_JSON = "items";
    private static final String KEY_VERSION = "version";
    private static final String KEY_FETCH_AT = "fetched_at";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private EduContentRepository() {}

    public interface Cb {
        void done(List<EduContent> items, boolean fromCloud);
    }

    /** 同步读取缓存；若无缓存则返回内置兜底内容。 */
    public static List<EduContent> cached(Context c) {
        if (c == null) return Collections.emptyList();
        try {
            SharedPreferences p = c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
            String raw = p.getString(KEY_JSON, "");
            if (raw != null && !raw.isEmpty()) {
                List<EduContent> list = parse(new JSONArray(raw));
                if (!list.isEmpty()) return list;
            }
        } catch (Exception ignored) {}
        return builtin(c);
    }

    /** 异步向后端刷新内容；网络异常时回调本地缓存（fromCloud=false）。 */
    public static void refreshAsync(Context c, Cb cb) {
        final Context app = c == null ? null : c.getApplicationContext();
        if (app == null) {
            if (cb != null) cb.done(Collections.emptyList(), false);
            return;
        }
        BackendClient.requestAsync(app, "GET", "/api/edu/content", null, null, res -> {
            List<EduContent> items = null;
            String version = "";
            if (res.code == 200 && !res.offline) {
                try {
                    JSONObject o = new JSONObject(res.body);
                    if (o.optBoolean("ok", false)) {
                        items = parse(o.optJSONArray("items"));
                        version = o.optString("version", "");
                    }
                } catch (Exception ignored) {}
            }
            boolean cloud = items != null && !items.isEmpty();
            if (cloud) {
                try {
                    app.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                            .putString(KEY_JSON, toJsonArray(items).toString())
                            .putString(KEY_VERSION, version)
                            .putLong(KEY_FETCH_AT, System.currentTimeMillis())
                            .apply();
                } catch (Exception ignored) {}
                cb.done(items, true);
            } else {
                cb.done(cached(app), false);
            }
        });
    }

    /** /media/xxx 解析为 baseUrl + /media/xxx；http(s) 原样返回。 */
    public static String resolveUrl(Context c, String url) {
        if (url == null) return "";
        String u = url.trim();
        if (u.isEmpty()) return "";
        if (u.startsWith("/")) return BackendClient.baseUrl(c) + u;
        return u;
    }

    /** 异步加载封面/海报图；失败时把 ImageView 置 GONE（由调用方保留渐变占位）。 */
    public static void loadImageAsync(Context c, String url, ImageView target) {
        final String resolved = resolveUrl(c, url);
        if (target == null) return;
        if (resolved.isEmpty()) {
            target.setImageDrawable(null);
            target.setVisibility(ImageView.GONE);
            return;
        }
        target.setTag(resolved);
        new Thread(() -> {
            Bitmap bmp = null;
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(resolved).openConnection();
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(10000);
                conn.setRequestMethod("GET");
                if (conn.getResponseCode() == 200) {
                    try (InputStream in = conn.getInputStream()) {
                        bmp = BitmapFactory.decodeStream(in);
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
            final Bitmap b = bmp;
            MAIN.post(() -> {
                if (resolved.equals(target.getTag())) {
                    if (b != null) {
                        target.setImageBitmap(b);
                        target.setVisibility(ImageView.VISIBLE);
                    } else {
                        target.setImageDrawable(null);
                        target.setVisibility(ImageView.GONE);
                    }
                }
            });
        }, "edu-cover").start();
    }

    private static List<EduContent> parse(JSONArray arr) throws Exception {
        List<EduContent> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null) out.add(EduContent.fromJson(o));
        }
        Collections.sort(out, Comparator.comparingInt((EduContent x) -> -x.sortOrder)
                .thenComparing(x -> x.updatedAt, Comparator.reverseOrder()));
        return out;
    }

    private static JSONArray toJsonArray(List<EduContent> list) throws Exception {
        JSONArray arr = new JSONArray();
        for (EduContent x : list) {
            JSONObject o = new JSONObject();
            o.put("id", x.id).put("kind", x.kind).put("title", x.title)
                    .put("summary", x.summary).put("body", x.body)
                    .put("coverUrl", x.coverUrl).put("mediaUrl", x.mediaUrl)
                    .put("durationLabel", x.durationLabel).put("source", x.source)
                    .put("author", x.author).put("tags", x.tags)
                    .put("disclaimer", x.disclaimer).put("status", x.status)
                    .put("updatedAt", x.updatedAt).put("views", x.views)
                    .put("version", x.version).put("sortOrder", x.sortOrder);
            arr.put(o);
        }
        return arr;
    }

    /** 与 strings.xml 同步的内置兜底内容（负 id 标识本地种子）。 */
    private static List<EduContent> builtin(Context c) {
        List<EduContent> out = new ArrayList<>();
        String[] vt = {c.getString(R.string.edu_video_1_title), c.getString(R.string.edu_video_2_title),
                c.getString(R.string.edu_video_3_title), c.getString(R.string.edu_video_4_title)};
        String[] vd = {c.getString(R.string.edu_video_1_desc), c.getString(R.string.edu_video_2_desc),
                c.getString(R.string.edu_video_3_desc), c.getString(R.string.edu_video_4_desc)};
        String[] vm = {c.getString(R.string.edu_video_1_dur), c.getString(R.string.edu_video_2_dur),
                c.getString(R.string.edu_video_3_dur), c.getString(R.string.edu_video_4_dur)};
        String[] vtags = {"康复训练,日常预防", "设备佩戴,校准", "工效学,DEVIATION_COMBO", "物理治疗,热敷"};
        for (int i = 0; i < vt.length; i++) {
            out.add(EduContent.seed(-(i + 1), "video", vt[i], vd[i], "", vm[i], vtags[i]));
        }
        String[] at = {c.getString(R.string.edu_article_1_title), c.getString(R.string.edu_article_2_title),
                c.getString(R.string.edu_article_3_title), c.getString(R.string.edu_article_4_title)};
        String[] as = {c.getString(R.string.edu_article_1_summary), c.getString(R.string.edu_article_2_summary),
                c.getString(R.string.edu_article_3_summary), c.getString(R.string.edu_article_4_summary)};
        String[] ab = {c.getString(R.string.edu_article_1_desc), c.getString(R.string.edu_article_2_desc),
                c.getString(R.string.edu_article_3_desc), c.getString(R.string.edu_article_4_desc)};
        String[] am = {c.getString(R.string.edu_article_1_meta), c.getString(R.string.edu_article_2_meta),
                c.getString(R.string.edu_article_3_meta), c.getString(R.string.edu_article_4_meta)};
        String[] atags = {"负荷指数,SUSTAINED_FLEX", "姿态,DEVIATION_COMBO",
                "就医提示,HIGH_FLEX", "康复训练,LOW_ROM_GUARD"};
        for (int i = 0; i < at.length; i++) {
            out.add(EduContent.seed(-(5 + i), "article", at[i], as[i], ab[i], am[i].split(" · ")[0], atags[i]));
        }
        return out;
    }
}
