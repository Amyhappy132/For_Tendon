package com.example.tendonai;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.VideoView;

import androidx.appcompat.app.AppCompatActivity;

/**
 * 科普视频全屏详情页。
 *
 * 布局为根 LinearLayout（纵向）：顶部栏（左上角返回按钮）+ ScrollView 内容。
 * 配色全部来自 @color/*，随系统日/夜模式自动切换，与文章详情页 / 科普页一致。
 *
 * 当前 4 条科普视频为文字讲解，暂无媒体文件，因此展示主题渐变播放占位；
 * 后续接入真实视频时，只需传 EXTRA_VIDEO_URL（或 EXTRA_POSTER_RES），
 * 无需改动布局与 Activity。
 */
public class VideoDetailActivity extends AppCompatActivity {

    public static final String EXTRA_TITLE = "video_title";
    public static final String EXTRA_META = "video_meta";
    public static final String EXTRA_DESC = "video_desc";
    /** 可选：视频地址（http/https 或本地 file://）；为空时显示占位提示。 */
    public static final String EXTRA_VIDEO_URL = "video_url";
    /** 可选：海报图片资源 id；0 表示无海报，ImageView 保持 GONE。 */
    public static final String EXTRA_POSTER_RES = "video_poster_res";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_video_detail);

        findViewById(R.id.btnVideoBack).setOnClickListener(v -> finish());

        Intent intent = getIntent();
        setText(R.id.tvVideoTitle, intent.getStringExtra(EXTRA_TITLE), R.string.edu_section_videos);
        setText(R.id.tvVideoMeta, intent.getStringExtra(EXTRA_META), 0);
        setText(R.id.tvVideoDesc, intent.getStringExtra(EXTRA_DESC), R.string.edu_detail_empty);

        View placeholder = findViewById(R.id.videoPlaceholder);
        VideoView videoView = findViewById(R.id.videoView);
        ImageView poster = findViewById(R.id.ivVideoPoster);

        String url = intent.getStringExtra(EXTRA_VIDEO_URL);
        int posterRes = intent.getIntExtra(EXTRA_POSTER_RES, 0);
        if (url != null && !url.trim().isEmpty()) {
            // 有真实视频：隐藏占位，交给 VideoView 加载（不自动播放）
            placeholder.setVisibility(View.GONE);
            videoView.setVisibility(View.VISIBLE);
            videoView.setVideoURI(Uri.parse(url.trim()));
        } else if (posterRes != 0) {
            // 仅有海报：海报覆盖在渐变占位之上，仍保留播放提示
            poster.setImageResource(posterRes);
            poster.setVisibility(View.VISIBLE);
        } else {
            poster.setImageDrawable(null);
            poster.setVisibility(View.GONE);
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
