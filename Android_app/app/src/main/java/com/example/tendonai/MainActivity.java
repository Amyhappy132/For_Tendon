package com.example.tendonai;

import android.os.Bundle;

import androidx.appcompat.app.AppCompatActivity;
import androidx.fragment.app.Fragment;

import com.example.tendonai.ble.BleManager;
import com.example.tendonai.data.DeviceReporter;
import com.example.tendonai.data.MetricsStore;
import com.example.tendonai.fragment.BandFragment;
import com.example.tendonai.fragment.CommandFragment;
import com.example.tendonai.fragment.ConsultFragment;
import com.example.tendonai.fragment.HomeFragment;
import com.example.tendonai.fragment.ProfileFragment;
import com.google.android.material.bottomnavigation.BottomNavigationView;

/**
 * 5 个 Tab 的宿主 Activity。
 *
 * 导航顺序：首页 / 理疗 / 手环连接 / 咨询 / 我的
 *   - 原第 2 位「指令发送」现为「理疗」；
 *   - 第 4 位「数据」改成「咨询」（登录 + AI / 人工同一会话）；
 *   - 最右新增「我的」，用于编辑姓名等个人资料并同步云端。
 *
 * 这里只负责切页面 + 把 MetricsStore 挂到 BLE 上，
 * 业务数据全部由各 Fragment 从 MetricsStore 取。
 */
public class MainActivity extends AppCompatActivity {

    private BottomNavigationView bottomNav;
    private int currentTab = R.id.nav_home;

    /** 下一次创建「手环连接」页时，是否直接弹出「搜索附近设备」。 */
    private boolean openPickerOnBand;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        // 把指标仓库挂到 BLE 上：不管当前在哪个 Tab，都能持续累加 jointDeg
        MetricsStore.get(this).attach();

        // 上次已接入局域网主机：直接恢复 1Hz 上报，不用再进咨询页触发一次
        DeviceReporter.get(this).start();

        bottomNav = findViewById(R.id.bottom_nav);
        bottomNav.setOnItemSelectedListener(item -> {
            currentTab = item.getItemId();
            return selectFragment(currentTab);
        });

        // 恢复上次选中的 Tab（旋转屏幕 / 重建时）
        if (savedInstanceState != null) {
            currentTab = savedInstanceState.getInt("currentTab", R.id.nav_home);
            bottomNav.setSelectedItemId(currentTab);
        } else {
            selectFragment(R.id.nav_home);
        }

        // 首次安装自动进一次使用指导（看过就记住，之后从首页右上角进入）
        if (savedInstanceState == null) {
            android.content.SharedPreferences sp =
                    getSharedPreferences("tendonai_ui", MODE_PRIVATE);
            if (!sp.getBoolean("guide_seen", false)) {
                sp.edit().putBoolean("guide_seen", true).apply();
                startActivity(new android.content.Intent(this, GuideActivity.class));
            }
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        // 已配对过 ESP32-C3 且权限齐全时静默重连，首页/数据页才有实时数据
        BleManager.get(this).autoReconnectIfPossible();
    }

    @Override
    protected void onStop() {
        super.onStop();
        // 退到后台时把当天的统计落盘
        MetricsStore.get(this).flush();
        // 待上传样本赶紧发一次，别等攒够一批
        DeviceReporter.get(this).flushAsync();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt("currentTab", currentTab);
    }

    /**
     * 首页点「未连接装置」时跳到手环页。
     *
     * <p>没连上装置就直接把手环页的「搜索附近设备」一起打开——用户点这一行
     * 想干的就是"把装置连上"，落到一个还要再找按钮的页面上等于白跳一次。
     * 已经连上就只切页面（那边可以直接断开 / 忘记）。
     */
    public void openBandTab() {
        openPickerOnBand = !BleManager.get(this).isReady();
        if (bottomNav != null) {
            bottomNav.setSelectedItemId(R.id.nav_band);
        }
    }

    /** 「我的」页未登录时点「去登录」，直接落到咨询页的登录入口。 */
    public void openConsultTab() {
        if (bottomNav != null) {
            bottomNav.setSelectedItemId(R.id.nav_consult);
        }
    }

    /** 供其他页面跳转到指定 Tab（咨询页去登录 → 我的；我的 → 手环连接等）。 */
    public void selectTab(int itemId) {
        if (bottomNav != null) {
            bottomNav.setSelectedItemId(itemId);
        }
    }

    /** 根据底部导航 id 切换 Fragment。 */
    private boolean selectFragment(int itemId) {
        if (isFinishing() || isDestroyed()) return false;

        Fragment fragment;
        if (itemId == R.id.nav_home) {
            fragment = new HomeFragment();
        } else if (itemId == R.id.nav_command) {
            fragment = new CommandFragment();
        } else if (itemId == R.id.nav_band) {
            fragment = BandFragment.newInstance(openPickerOnBand);
            openPickerOnBand = false;
        } else if (itemId == R.id.nav_consult) {
            fragment = new ConsultFragment();
        } else if (itemId == R.id.nav_profile) {
            fragment = new ProfileFragment();
        } else {
            return false;
        }

        // commitAllowingStateLoss：从后台恢复 / 锁屏瞬间切 Tab 时，
        // onSaveInstanceState 已经执行，commit() 会抛 IllegalStateException。
        getSupportFragmentManager()
                .beginTransaction()
                .replace(R.id.fragment_container, fragment)
                .commitAllowingStateLoss();

        return true;
    }
}
