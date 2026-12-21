package com.example.tendonai;

import android.content.Intent;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.ImageView;
import android.widget.MediaController;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import androidx.appcompat.app.AppCompatActivity;

import com.example.tendonai.data.EduContentRepository;

/**
 * 科普视频全屏详情页。
 *
 * 布局为根 LinearLayout（纵向）：顶部栏（左上角返回按钮）+ ScrollView 内容。
 * 配色全部来自 @color/*，随系统日/夜模式自动切换，与文章详情页 / 科普页一致。
 *
 * 媒体能力：
 *   - 传 EXTRA_VIDEO_URL 时显示 VideoView + MediaController（支持播放/暂停/拖动进度，
 *     后端 HttpUtil.file 已支持 HTTP Range 206）；
 *   - 加载失败自动回退占位并给出错误提示，不会留下黑屏；
 *   - EXTRA_POSTER_URL / EXTRA_POSTER_RES 可显示网络或本地封面，起播后自动隐藏。
 *   - 无视频地址时展示主题渐变占位与文字讲解。
 */
public class VideoDetailActivity extends AppCompatActivity {

    public static final String EXTRA_TITLE = "video_title";
    public static final String EXTRA_META = "video_meta";
    public static final String EXTRA_DESC = "video_desc";
    public static final String EXTRA_SOURCE = "video_source";
    /** 可选云端免责声明，为空时用 strings.xml 默认值。 */
    public static final String EXTRA_DISCLAIMER = "video_disclaimer";
    /** 可选：视频地址（http/https 或本地 file://）；为空时显示占位提示。 */
    public static final String EXTRA_VIDEO_URL = "video_url";
    /** 可选：海报图片资源 id；0 表示无海报，ImageView 保持 GONE。 */
    public static final String EXTRA_POSTER_RES = "video_poster_res";
    /** 可选：云端海报 URL（/media/xxx.jpg 或 http(s)://）。 */
    public static final String EXTRA_POSTER_URL = "video_poster_url";

    private VideoView videoView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_video_detail);

        findViewById(R.id.btnVideoBack).setOnClickListener(v -> finish());

        Intent intent = getIntent();
        setText(R.id.tvVideoTitle, intent.getStringExtra(EXTRA_TITLE), R.string.edu_section_videos);
        String meta = intent.getStringExtra(EXTRA_META);
        String source = intent.getStringExtra(EXTRA_SOURCE);
        if (source != null && !source.trim().isEmpty()) {
            meta = (meta == null || meta.trim().isEmpty() ? "" : meta.trim() + " · ") + source.trim();
        }
        setText(R.id.tvVideoMeta, meta, 0);
        setText(R.id.tvVideoDesc, intent.getStringExtra(EXTRA_DESC), R.string.edu_detail_empty);
        setText(R.id.tvVideoDisclaimer, intent.getStringExtra(EXTRA_DISCLAIMER), R.string.edu_disclaimer);

        View placeholder = findViewById(R.id.videoPlaceholder);
        TextView placeholderText = findViewById(R.id.tvVideoPlaceholder);
        videoView = findViewById(R.id.videoView);
        ImageView poster = findViewById(R.id.ivVideoPoster);

        String url = intent.getStringExtra(EXTRA_VIDEO_URL);
        int posterRes = intent.getIntExtra(EXTRA_POSTER_RES, 0);
        String posterUrl = intent.getStringExtra(EXTRA_POSTER_URL);

        if (posterRes != 0) {
            poster.setImageResource(posterRes);
            poster.setVisibility(View.VISIBLE);
        } else if (posterUrl != null && !posterUrl.trim().isEmpty()) {
            EduContentRepository.loadImageAsync(this, posterUrl, poster);
        } else {
            poster.setImageDrawable(null);
            poster.setVisibility(View.GONE);
        }

        if (url != null && !url.trim().isEmpty()) {
            placeholder.setVisibility(View.GONE);
            videoView.setVisibility(View.VISIBLE);
            videoView.setMediaController(new MediaController(this));
            videoView.setVideoURI(Uri.parse(url.trim()));
            videoView.setOnPreparedListener(mp -> {
                poster.setVisibility(View.GONE);
                videoView.start();
            });
            videoView.setOnErrorListener((mp, what, extra) -> {
                videoView.setVisibility(View.GONE);
                placeholder.setVisibility(View.VISIBLE);
                placeholderText.setText(R.string.edu_video_pending);
                Toast.makeText(this, "视频加载失败，请检查网络或媒体地址", Toast.LENGTH_LONG).show();
                return true;
            });
            videoView.setOnCompletionListener(mp ->
                    Toast.makeText(this, "播放完成", Toast.LENGTH_SHORT).show());
        }
    }

    @Override
    protected void onDestroy() {
        if (videoView != null) {
            videoView.stopPlayback();
        }
        super.onDestroy();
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
