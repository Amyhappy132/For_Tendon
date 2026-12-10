package com.tendonai.backend.store;

import com.tendonai.backend.Principal;
import com.tendonai.backend.Profile;

/** 登录/授权存储接口：MySQL 与内存演示模式共用同一套 API。 */
public interface AuthStore {
    /** 管理平台登录；失败时 reason 非空。 */
    Result adminLogin(String username, String password, String ip);

    /** App 登录：必须勾选同意上传；每次登录都留一条授权记录。 */
    Result appLogin(String account, String password, boolean consent, String consentVersion, String ip);

    /** App 注册：账号不存在时创建 app_user + 凭据 + 授权。 */
    Result appRegister(String account, String password, String displayName, boolean consent,
                       String consentVersion, String ip);

    /** 撤回上传授权（写 consent_record.action=0）。 */
    void revokeConsent(Principal p, String ip);

    /** 读取用户资料；没有记录时返回仅含姓名的空档案。 */
    Profile loadProfile(Principal p);

    /** 保存资料并同步姓名；成功返回 null，失败返回原因。 */
    String saveProfile(Principal p, Profile profile);

    /** 启动时创建默认管理员（仅当用户表为空）。 */
    void bootstrap(String username, String password, String displayName);

    /**
     * 启动时确保演示医生账号存在（已存在同名账号就只补资料，不改密码）。
     * 医生端网页登录、App 选医生都依赖它，否则列表是空的没法联调。
     */
    void bootstrapDoctor(String username, String password, String displayName,
                         String department, String title, String specialty, String intro);

    record Result(Principal principal, String reason) {
        public boolean ok() { return principal != null; }
        public static Result fail(String reason) { return new Result(null, reason); }
        public static Result ok(Principal p) { return new Result(p, null); }
    }
}
