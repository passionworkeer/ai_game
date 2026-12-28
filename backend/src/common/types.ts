// 统一响应格式
export interface ApiResponse<T> {
  success: true;
  data: T;
}

export interface ApiError {
  success: false;
  error: {
    code: string;
    message: string;
  };
}

export type ApiResult<T> = ApiResponse<T> | ApiError;

// 错误码常量
export const ErrorCodes = {
  INVALID_DEVICE_ID: 'INVALID_DEVICE_ID',
  VALIDATION_ERROR: 'VALIDATION_ERROR',
  UNAUTHORIZED: 'UNAUTHORIZED',
  NOT_FOUND: 'NOT_FOUND',
  CHARACTER_NOT_FOUND: 'CHARACTER_NOT_FOUND',
  ALREADY_PURCHASED: 'ALREADY_PURCHASED',
  PURCHASE_VERIFY_FAILED: 'PURCHASE_VERIFY_FAILED',
  USER_NOT_FOUND: 'USER_NOT_FOUND',
  INTERNAL_ERROR: 'INTERNAL_ERROR',
} as const;

// JWT payload 结构（Phase 2 扩展）
export interface JwtPayload {
  sub: string;       // userId
  deviceId?: string; // 设备匿名时有值
  phone?: string;    // 手机登录时有值
  appleId?: string;  // Apple 登录时有值
  role?: string;    // admin | user (JWT 签名中可选)
  iat?: number;
  exp?: number;
}

// CurrentUser 注入结构
export interface CurrentUserPayload {
  userId: string;
  deviceId: string;
  phone?: string;
  appleId?: string;
  role?: string;
  isBanned?: boolean;
}
