package com.example.tendonai;

import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.example.tendonai.data.EduContent;
import com.example.tendonai.data.EduContentRepository;

import java.util.List;

/**
 * 科普「更多」全屏列表页（参考抖音的「更多」入口）。
 *
 * 根布局为 LinearLayout（纵向）：顶部返回栏 + 视频/文章标签 + ScrollView 内的
 * 垂直 LinearLayout 列表。数据来自 EduContentRepository（云端缓存或内置兜底），
 * 点击条目进入与科普页一致的全屏文章/视频详情页。
 */
public class EduMoreActivity extends AppCompatActivity {

    public static final String EXTRA_KIND = "edu_more_kind";

    private LinearLayout eduMoreList;
    private TextView tvEduMoreTitle;
    private TextView tvEduMoreEmpty;
    private TextView tvEduMoreVideo;
    private TextView tvEduMoreArticle;
    private View indEduMoreVideo;
    private View indEduMoreArticle;
    private List<EduContent> items;
    private boolean showingVideos = true;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_edu_more);

        findViewById(R.id.btnEduMoreBack).setOnClickListener(v -> finish());
        eduMoreList = findViewById(R.id.eduMoreList);
        tvEduMoreTitle = findViewById(R.id.tvEduMoreTitle);
        tvEduMoreEmpty = findViewById(R.id.tvEduMoreEmpty);
        tvEduMoreVideo = findViewById(R.id.tvEduMoreVideo);
        tvEduMoreArticle = findViewById(R.id.tvEduMoreArticle);
        indEduMoreVideo = findViewById(R.id.indEduMoreVideo);
        indEduMoreArticle = findViewById(R.id.indEduMoreArticle);

        findViewById(R.id.tabEduMoreVideo).setOnClickListener(v -> switchTab(true));
        findViewById(R.id.tabEduMoreArticle).setOnClickListener(v -> switchTab(false));

        items = EduContentRepository.cached(this);
        String kind = getIntent().getStringExtra(EXTRA_KIND);
        switchTab(!"article".equals(kind));

        // 顺手刷新一次云端内容，有更新时重绘当前标签
        EduContentRepository.refreshAsync(this, (fresh, fromCloud) -> {
            if (isFinishing() || isDestroyed()) return;
            items = fresh;
            render();
        });
    }

    private void switchTab(boolean videos) {
        showingVideos = videos;
        tvEduMoreTitle.setText(videos ? R.string.edu_section_videos : R.string.edu_section_articles);
        tvEduMoreVideo.setTextColor(ContextCompat.getColor(this,
                videos ? R.color.primary : R.color.text_secondary));
        tvEduMoreArticle.setTextColor(ContextCompat.getColor(this,
                videos ? R.color.text_secondary : R.color.primary));
        indEduMoreVideo.setBackgroundColor(ContextCompat.getColor(this,
                videos ? R.color.primary : R.color.divider));
        indEduMoreArticle.setBackgroundColor(ContextCompat.getColor(this,
                videos ? R.color.divider : R.color.primary));
        render();
    }

    /** 按当前标签把条目垂直排进 eduMoreList；文章行之间夹 1dp 分隔线。 */
    private void render() {
        eduMoreList.removeAllViews();
        if (items == null) items = EduContentRepository.cached(this);
        LayoutInflater inf = LayoutInflater.from(this);
        float density = getResources().getDisplayMetrics().density;
        int shown = 0;

        for (EduContent item : items) {
            if (item == null || item.isVideo() != showingVideos) continue;
            if (!showingVideos && eduMoreList.getChildCount() > 0) {
                View line = new View(this);
                int h = Math.max(1, (int) (density + 0.5f));
                int m = (int) (14 * density + 0.5f);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, h);
                lp.setMargins(m, 0, m, 0);
                line.setLayoutParams(lp);
                line.setBackgroundColor(ContextCompat.getColor(this, R.color.divider));
                eduMoreList.addView(line);
            }
            View row = inf.inflate(
                    showingVideos ? R.layout.item_edu_video_full : R.layout.item_edu_article,
                    eduMoreList, false);
            if (showingVideos) {
                ((TextView) row.findViewById(R.id.tvEduVideoTitle)).setText(item.title);
                ((TextView) row.findViewById(R.id.tvEduVideoMeta)).setText(
                        item.durationLabel.isEmpty() ? item.metaLine() : item.durationLabel + " · " + item.metaLine());
                ((TextView) row.findViewById(R.id.tvEduVideoDesc)).setText(
                        item.summary.isEmpty() ? item.body : item.summary);
                EduContentRepository.loadImageAsync(this, item.coverUrl,
                        (ImageView) row.findViewById(R.id.ivEduVideoCover));
                row.setOnClickListener(v -> openVideo(item));
            } else {
                ((TextView) row.findViewById(R.id.tvEduArticleTitle)).setText(item.title);
                ((TextView) row.findViewById(R.id.tvEduArticleSummary)).setText(item.summary);
                ((TextView) row.findViewById(R.id.tvEduArticleMeta)).setText(item.metaLine());
                EduContentRepository.loadImageAsync(this, item.coverUrl,
                        (ImageView) row.findViewById(R.id.ivEduArticleThumb));
                row.setOnClickListener(v -> openArticle(item));
            }
            eduMoreList.addView(row);
            shown++;
        }
        tvEduMoreEmpty.setVisibility(shown == 0 ? View.VISIBLE : View.GONE);
        eduMoreList.setVisibility(shown == 0 ? View.GONE : View.VISIBLE);
    }

    private void openVideo(EduContent item) {
        Intent i = new Intent(this, VideoDetailActivity.class);
        i.putExtra(VideoDetailActivity.EXTRA_TITLE, item.title);
        i.putExtra(VideoDetailActivity.EXTRA_META,
                item.durationLabel.isEmpty() ? item.metaLine() : item.durationLabel + " · " + item.metaLine());
        i.putExtra(VideoDetailActivity.EXTRA_DESC, item.summary.isEmpty() ? item.body : item.summary);
        i.putExtra(VideoDetailActivity.EXTRA_VIDEO_URL,
                EduContentRepository.resolveUrl(this, item.mediaUrl));
        i.putExtra(VideoDetailActivity.EXTRA_POSTER_URL, item.coverUrl);
        i.putExtra(VideoDetailActivity.EXTRA_SOURCE, item.source);
        i.putExtra(VideoDetailActivity.EXTRA_DISCLAIMER, item.disclaimer);
        startActivity(i);
    }

    private void openArticle(EduContent item) {
        Intent i = new Intent(this, ArticleDetailActivity.class);
        i.putExtra(ArticleDetailActivity.EXTRA_TITLE, item.title);
        i.putExtra(ArticleDetailActivity.EXTRA_META, item.metaLine());
        i.putExtra(ArticleDetailActivity.EXTRA_SUMMARY, item.summary);
        i.putExtra(ArticleDetailActivity.EXTRA_BODY,
                item.body.isEmpty() ? item.summary : item.body);
        i.putExtra(ArticleDetailActivity.EXTRA_COVER_URL, item.coverUrl);
        i.putExtra(ArticleDetailActivity.EXTRA_DISCLAIMER, item.disclaimer);
        startActivity(i);
    }
}
