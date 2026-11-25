package com.example.tendonai;

import android.os.Bundle;

import androidx.appcompat.app.AppCompatActivity;

/**
 * 使用指导页。
 *
 * <p>第一次打开 App 会自动进入一次（看过就记住），之后可以从首页右上角的
 * 「使用指导」随时再打开。
 *
 * <p>内容全部是静态文案：6 个步骤 + 4 条常见问题。写这一页的原因是
 * 主要流程（佩戴 → 连接 → 校准 → 设置热敷/振动 → 看数据）跨了 4 个 Tab，
 * 没人带着走一遍很容易卡在"连上了但没数据"或者"热敷不热"上。
 */
public class GuideActivity extends AppCompatActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_guide);

        findViewById(R.id.btnBack).setOnClickListener(v -> finish());
    }
}
