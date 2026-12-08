package com.tendonai.backend;

/** 登录主体。role: ADMIN / DOCTOR / PATIENT。 */
public record Principal(long id, String account, String name, String userType, String role, String consentVersion) {
    public boolean canViewDoctor() { return "ADMIN".equals(role) || "DOCTOR".equals(role); }
    public boolean canViewOperation() { return "ADMIN".equals(role); }
}
