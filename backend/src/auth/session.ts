import { JwtService } from '@nestjs/jwt';
import type { JwtPayload } from '../common/types';

/** Use the configured signing lifetime, including non-default JWT_EXPIRES_IN. */
export function issueSession(jwt: JwtService, payload: JwtPayload) {
  const token = jwt.sign(payload);
  // Only inspect the token just created here. Incoming tokens require verification.
  const expiresAt = jwt.decode<JwtPayload>(token)?.exp;
  if (typeof expiresAt !== 'number' || !Number.isSafeInteger(expiresAt)) {
    throw new Error('Session expiration is required');
  }
  return { token, expiresAt };
}
