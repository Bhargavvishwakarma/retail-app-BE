package com.retail.dto;

import com.retail.model.AppUser;
import com.retail.model.UserRole;
import java.time.LocalDateTime;
import java.util.UUID;

public record AuthResponse(String token, String tokenType, long expiresIn, UserInfo user, String refreshToken) {
    public AuthResponse(String token, String tokenType, long expiresIn, UserInfo user) {
        this(token, tokenType, expiresIn, user, null);
    }
    public static AuthResponse from(String token, long expiresIn, AppUser user) {
        return new AuthResponse(token, "Bearer", expiresIn,
                UserInfo.from(user));
    }

    public static AuthResponse fromTenantToken(String token, long expiresIn, UUID userId, String name,
                                                String email, UserRole role, String workspaceTheme) {
        return new AuthResponse(token, "Bearer", expiresIn,
                new UserInfo(userId, name, email, role, workspaceTheme,
                        LocalDateTime.now(), true));
    }

    public static AuthResponse fromTenantSession(String token, long expiresIn, UUID userId, String name,
                                                  String email, UserRole role, String workspaceTheme,
                                                  String refreshToken) {
        return new AuthResponse(token, "Bearer", expiresIn,
                new UserInfo(userId, name, email, role, workspaceTheme,
                        LocalDateTime.now(), true), refreshToken);
    }

    public record UserInfo(UUID id, String name, String email, UserRole role, String workspaceTheme,
                           LocalDateTime createdAt, boolean active) {
        public static UserInfo from(AppUser user) {
            return new UserInfo(user.getId(), user.getName(), user.getEmail(), user.getRole(),
                    user.getWorkspaceTheme(), user.getCreatedAt(), user.isActive());
        }
    }
}
