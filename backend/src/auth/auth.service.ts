import { randomUUID } from 'node:crypto';
import { ConflictException, ForbiddenException, Injectable, Logger, UnauthorizedException } from '@nestjs/common';
import { Prisma } from '@prisma/client';
import { JwtService } from '@nestjs/jwt';
import { PrismaService } from '../prisma/prisma.service';
import { DeviceRegisterDto } from './dto/device-register.dto';
import { JwtPayload } from '../common/types';
import { issueSession } from './session';

function storedProfile(raw: string): Record<string, unknown> {
  try {
    const value: unknown = JSON.parse(raw);
    if (value && typeof value === 'object' && !Array.isArray(value)) return value as Record<string, unknown>;
  } catch {
    // Fail before moving or deleting data when an old profile needs repair.
  }
  throw new ConflictException({ code: 'PROFILE_CONFLICT', message: '账号资料格式异常，未迁移' });
}

@Injectable()
export class AuthService {
  private readonly logger = new Logger(AuthService.name);

  constructor(
    private readonly prisma: PrismaService,
    private readonly jwtService: JwtService,
  ) {}

  async deviceRegister(dto: DeviceRegisterDto): Promise<{
    token: string;
    expiresAt: number;
    userId: string;
  }> {
    const deviceId = dto.deviceId;
    // 日志只打前 8 位（脱敏）
    const deviceIdShort = deviceId.slice(0, 8);

    let user = await this.prisma.user.findUnique({
      where: { deviceId },
    });

    if (!user) {
      try {
        user = await this.prisma.user.create({ data: { deviceId } });
        this.logger.log(`New user created, deviceId: ${deviceIdShort}...`);
      } catch (error) {
        // Another first registration may have won the unique deviceId insert.
        if (!(error instanceof Prisma.PrismaClientKnownRequestError && error.code === 'P2002')) throw error;
        user = await this.prisma.user.findUnique({ where: { deviceId } });
        if (!user) throw error;
      }
    } else {
      this.logger.log(`Existing user login, deviceId: ${deviceIdShort}...`);
    }

    const payload: JwtPayload = {
      sub: user.id,
      deviceId: user.deviceId,
    };

    return { ...issueSession(this.jwtService, payload), userId: user.id };
  }

  /**
   * P1-B2: 手机号登录（设备匿名 → 手机号账号）
   * 新建账号使用独立设备标识，已有匿名资料通过显式迁移合并
   */
  async phoneLogin(phone: string): Promise<{
    token: string;
    expiresAt: number;
    userId: string;
    isNewUser: boolean;
  }> {
    let user = await this.prisma.user.findUnique({
      where: { phone },
    });

    let isNewUser = false;
    if (!user) {
      user = await this.prisma.user.create({
        data: {
          phone,
          deviceId: randomUUID(),
          nickname: phone.slice(0, 3) + '****' + phone.slice(-4),
        },
      });
      isNewUser = true;
      this.logger.log('New user created via phone login: userId=' + user.id.slice(0, 8));
    } else {
      this.logger.log('Existing user login via phone: userId=' + user.id.slice(0, 8));
    }

    const payload: JwtPayload = {
      sub: user.id,
      phone: user.phone || undefined,
      deviceId: user.deviceId,
    };

    return { ...issueSession(this.jwtService, payload), userId: user.id, isNewUser };
  }

  /**
   * Both identities must already be signed in. Never infer the destination
   * from a database search. Preserve both accounts if a purchase conflicts.
   */
  async mergeDeviceToPhone(
    currentUserId: string,
    deviceId: string,
    targetType: 'phone' | 'apple',
    targetToken: string,
  ): Promise<{ mergedUserId: string; purchaseCount: number; profileJson: string }> {
    let target: JwtPayload;
    try {
      target = await this.jwtService.verifyAsync<JwtPayload>(targetToken);
    } catch {
      throw new UnauthorizedException('请重新登录目标账号');
    }

    const field = targetType === 'phone' ? 'phone' : 'appleId';
    if (!target.sub || target.sub === currentUserId || !target[field]) {
      throw new ForbiddenException('目标账号类型不匹配');
    }

    return this.prisma.$transaction(async (tx) => {
      const source = await tx.user.findUnique({ where: { id: currentUserId } });
      const destination = await tx.user.findUnique({ where: { id: target.sub } });
      if (!source || source.isBanned || source.role !== 'user' || source.phone || source.appleId || source.unionId ||
          source.deviceId !== deviceId || !destination || destination.isBanned ||
          destination[field] !== target[field]) {
        throw new ForbiddenException('账号不符合迁移条件');
      }

      const profileJson = JSON.stringify({
        ...storedProfile(source.profileJson),
        ...storedProfile(destination.profileJson),
      });
      try {
        await tx.purchase.updateMany({
          where: { userId: source.id },
          data: { userId: destination.id },
        });
      } catch (error) {
        if (error instanceof Error && 'code' in error && error.code === 'P2002') {
          throw new ConflictException({ code: 'PURCHASE_CONFLICT', message: '两个账号已有相同角色，未迁移' });
        }
        throw error;
      }
      await tx.user.update({ where: { id: destination.id }, data: { profileJson } });
      await tx.user.delete({ where: { id: source.id } });
      const purchaseCount = await tx.purchase.count({ where: { userId: destination.id } });
      return { mergedUserId: destination.id, purchaseCount, profileJson };
    });
  }
}
