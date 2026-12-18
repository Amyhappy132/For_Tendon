package com.example.tendonai;

import android.content.Intent;
import android.os.Bundle;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

/**
 * 科普文章全屏详情页。
 *
 * 布局为根 LinearLayout（纵向）：顶部栏（左上角返回按钮）+ ScrollView 正文。
 * 配色全部来自 @color/*，随系统日/夜模式自动切换，与科普页/「我的」页一致。
 */
public class ArticleDetailActivity extends AppCompatActivity {

    public static final String EXTRA_TITLE = "article_title";
    public static final String EXTRA_META = "article_meta";
    public static final String EXTRA_SUMMARY = "article_summary";
    public static final String EXTRA_BODY = "article_body";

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
