package com.example.tendonai;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.example.tendonai.data.EduContentRepository;

/**
 * 科普文章全屏详情页。
 *
 * 布局为根 LinearLayout（纵向）：顶部栏（左上角返回按钮）+ ScrollView 正文。
 * 配色全部来自 @color/*，随系统日/夜模式自动切换，与文章详情页 / 科普页一致。
 * 内容（标题、来源、摘要、正文、封面 URL、免责声明）来自 MySQL edu_content，
 * 由 EduConsultFragment 通过 Intent 传入；无封面图时 ImageView 保持 GONE。
 */
public class ArticleDetailActivity extends AppCompatActivity {

    public static final String EXTRA_TITLE = "article_title";
    public static final String EXTRA_META = "article_meta";
    public static final String EXTRA_SUMMARY = "article_summary";
    public static final String EXTRA_BODY = "article_body";
    /** 可选封面图片资源 id；0 表示无图片，ImageView 保持 GONE。 */
    public static final String EXTRA_COVER_RES = "article_cover_res";
    /** 可选云端封面 URL（/media/xxx.jpg 或 http(s)://）。 */
    public static final String EXTRA_COVER_URL = "article_cover_url";
    /** 可选云端免责声明，为空时用 strings.xml 默认值。 */
    public static final String EXTRA_DISCLAIMER = "article_disclaimer";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_article_detail);

        findViewById(R.id.btnArticleBack).setOnClickListener(v -> finish());

        Intent intent = getIntent();
        setText(R.id.tvArticleTitle, intent.getStringExtra(EXTRA_TITLE), R.string.edu_section_articles);
        setText(R.id.tvArticleMeta, intent.getStringExtra(EXTRA_META), R.string.edu_section_articles);
        setText(R.id.tvArticleSummary, intent.getStringExtra(EXTRA_SUMMARY), 0);
        setText(R.id.tvArticleBody, intent.getStringExtra(EXTRA_BODY), R.string.edu_detail_empty);
        setText(R.id.tvArticleDisclaimer, intent.getStringExtra(EXTRA_DISCLAIMER), R.string.edu_disclaimer);

        View coverBox = findViewById(R.id.articleCover);
        ImageView cover = findViewById(R.id.ivArticleCover);
        int coverRes = intent.getIntExtra(EXTRA_COVER_RES, 0);
        String coverUrl = intent.getStringExtra(EXTRA_COVER_URL);
        if (coverRes != 0) {
            cover.setImageResource(coverRes);
            cover.setVisibility(View.VISIBLE);
            coverBox.setVisibility(View.VISIBLE);
        } else if (coverUrl != null && !coverUrl.trim().isEmpty()) {
            coverBox.setVisibility(View.VISIBLE);
            EduContentRepository.loadImageAsync(this, coverUrl, cover);
        } else {
            cover.setImageDrawable(null);   //没有图片就隐藏
            cover.setVisibility(View.GONE);
            coverBox.setVisibility(View.GONE);
        }
    }

    private void setText(int viewId, String value, int fallbackRes) {
        TextView tv = findViewById(viewId);
        if (value == null || value.trim().isEmpty()) {
            tv.setText(fallbackRes == 0 ? "" : getString(fallbackRes));
        } else {
            tv.setText(value.trim());
        }
    }
}
