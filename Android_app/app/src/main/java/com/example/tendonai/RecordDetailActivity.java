package com.example.tendonai;

import android.os.Bundle;
import android.view.View;
import androidx.appcompat.app.AppCompatActivity;
import com.example.tendonai.databinding.ActivityRecordDetailBinding;

/**
 * 记录详情 (Record Detail) screen.
 *
 * Reached from the Home tab's "记录症状" action (and any other entry point you add).
 * The UI is fully built in res/layout/activity_record_detail.xml; wire up the
 * data and click handlers below.
 */
public class RecordDetailActivity extends AppCompatActivity {

    private ActivityRecordDetailBinding binding;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        binding = ActivityRecordDetailBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());

        binding.btnBack.setOnClickListener(v -> finish());
        binding.btnShare.setOnClickListener(v -> onShare());
        binding.btnFullReport.setOnClickListener(v -> onViewFullReport());

        // TODO: load the record passed via Intent extras and bind the fields.
        loadRecord();
    }

    private void loadRecord() {
        // TODO: implement — read record id from getIntent() and populate
        // pain score, pain part, duration, cause, AI analysis, TCM viewpoint.
        // long recordId = getIntent().getLongExtra("record_id", -1);
        // Record record = repository.getRecord(recordId);
        // binding.painScoreValue.setText(...);
    }

    private void onShare() {
        // TODO: implement — share the record (system share sheet / image export).
    }

    private void onViewFullReport() {
        // TODO: implement — open the full analysis report screen.
    }
}
