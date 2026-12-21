package com.example.tendonai.data;

import org.json.JSONObject;

import java.util.Locale;

/**
 * 科普内容条目（视频 / 文章），与后端 /api/edu/content 返回的 JSON 一一对应。
 * 数据来源：MySQL edu_content 表；断网或未拉到云端数据时由 EduContentRepository 回落内置内容。
 */
public final class EduContent {
    public final long id;
    public final String kind;          // video / article
    public final String title;
    public final String summary;
    public final String body;
    public final String coverUrl;
    public final String mediaUrl;
    public final String durationLabel;
    public final String source;
    public final String author;
    public final String tags;
    public final String disclaimer;
    public final String status;
    public final String updatedAt;
    public final int views;
    public final int version;
    public final int sortOrder;

    public EduContent(long id, String kind, String title, String summary, String body,
                      String coverUrl, String mediaUrl, String durationLabel,
                      String source, String author, String tags, String disclaimer,
                      String status, String updatedAt, int views, int version, int sortOrder) {
        this.id = id;
        this.kind = kind == null ? "article" : kind;
        this.title = str(title);
        this.summary = str(summary);
        this.body = str(body);
        this.coverUrl = str(coverUrl);
        this.mediaUrl = str(mediaUrl);
        this.durationLabel = str(durationLabel);
        this.source = str(source);
        this.author = str(author);
        this.tags = str(tags);
        this.disclaimer = str(disclaimer);
        this.status = str(status);
        this.updatedAt = str(updatedAt);
        this.views = views;
        this.version = version;
        this.sortOrder = sortOrder;
    }

    public static EduContent fromJson(JSONObject o) {
        return new EduContent(
                o.optLong("id", 0),
                o.optString("kind", "article"),
                o.optString("title", ""),
                o.optString("summary", ""),
                o.optString("body", ""),
                o.optString("coverUrl", ""),
                o.optString("mediaUrl", ""),
                o.optString("durationLabel", ""),
                o.optString("source", ""),
                o.optString("author", ""),
                o.optString("tags", ""),
                o.optString("disclaimer", ""),
                o.optString("status", "published"),
                o.optString("updatedAt", ""),
                o.optInt("views", 0),
                o.optInt("version", 1),
                o.optInt("sortOrder", 0));
    }

    /** 内置兜底内容构造（负 id 表示未入库的本地种子）。 */
    public static EduContent seed(long id, String kind, String title, String summary,
                                  String body, String durationLabel, String tags) {
        return new EduContent(id, kind, title, summary, body, "", "", durationLabel,
                "TendonAI 内置科普", "", tags,
                "科普内容仅供参考，不能替代医生诊断；疼痛持续或加重请及时就医。",
                "published", "", 0, 1, (int) (100 - id));
    }

    public boolean isVideo() { return "video".equals(kind); }

    /** 标题、摘要、标签、来源不区分大小写匹配搜索词。 */
    public boolean matches(String query) {
        if (query == null || query.trim().isEmpty()) return true;
        String q = query.trim().toLowerCase(Locale.CHINA);
        return (title + " " + summary + " " + tags + " " + source)
                .toLowerCase(Locale.CHINA).contains(q);
    }

    /** 详情页元信息：来源 · 更新时间 · 阅读量（仅展示已填字段）。 */
    public String metaLine() {
        StringBuilder b = new StringBuilder();
        if (!source.isEmpty()) b.append(source);
        if (!updatedAt.isEmpty()) {
            if (b.length() > 0) b.append(" · ");
            b.append(updatedAt.length() >= 10 ? updatedAt.substring(0, 10) : updatedAt);
        }
        if (views > 0) {
            if (b.length() > 0) b.append(" · ");
            b.append(views > 999 ? (views / 1000) + "."
                    + ((views % 1000) / 100) + "k 阅读" : views + " 阅读");
        }
        return b.toString();
    }

    private static String str(String s) { return s == null ? "" : s; }
}
