import { ConflictException, ForbiddenException, UnauthorizedException } from '@nestjs/common';
import { JwtService } from '@nestjs/jwt';
import { Test } from '@nestjs/testing';
import { AppModule } from '../../app.module';
import { configureApi } from '../../configure-api';
import request from 'supertest';
import { execFileSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { PrismaService } from '../../prisma/prisma.service';
import { AuthService } from '../auth.service';
import { AppleService } from '../apple.service';
import { PurchasesService } from '../../purchases/purchases.service';
import { issueSession } from '../session';
import { recordActivity } from '../strategies/jwt.strategy';

describe('Companion API and migration on a disposable SQLite database', () => {
  const scratch = mkdtempSync(join(tmpdir(), 'companion-merge-'));
  const url = pathToFileURL(join(scratch, 'fixture.db')).href;
  const prisma = new PrismaService({ datasources: { db: { url } } });
  const jwt = new JwtService({ secret: randomUUID(), signOptions: { expiresIn: '5m' } });
  const service = new AuthService(prisma, jwt);

  beforeAll(async () => {
    execFileSync(process.execPath, [require.resolve('prisma'), 'db', 'push', '--skip-generate'], {
      env: { ...process.env, DATABASE_URL: url, CHECKPOINT_DISABLE: '1' },
      stdio: 'pipe',
    });
    await prisma.$connect();
  }, 120_000);

  afterAll(async () => {
    await prisma.$disconnect();
    rmSync(scratch, { recursive: true, force: true });
  });

  it('registers the Android demo, lists characters, records a demo purchase and round-trips a summary', async () => {
    const module = await Test.createTestingModule({ imports: [AppModule] })
      .overrideProvider(PrismaService).useValue(prisma).compile();
    const app = module.createNestApplication({ logger: false });
    configureApi(app);
    try {
      await app.listen(0, '127.0.0.1');
      const api = request(app.getHttpServer());
      const character = await prisma.character.create({
        data: { code: randomUUID(), name: 'fixture', description: '', price: 10, assetsUrl: '', systemPrompt: '' },
      });
      const device = { deviceId: randomUUID(), platform: 'android', clientVersion: '1.0.0' };
      const login = await api.post('/api/v1/auth/device').send(device).expect(200);
      const { userId, token, expiresAt } = login.body.data;
      expect(expiresAt).toBeGreaterThan(Math.floor(Date.now() / 1000));
      const auth = 'Bearer ' + token;
      const list = () => api.get('/api/v1/characters').set('Authorization', auth).expect(200);
      expect((await list()).body.data.characters).toContainEqual(expect.objectContaining({ id: character.id, isOwned: false }));
      const purchase = { characterId: character.id, channel: 'wechat', paidAmount: 10, paidAt: Date.now() };
      const verify = (amount: number) => api.post('/api/v1/purchase/verify')
        .set('Authorization', auth).send({ ...purchase, paidAmount: amount });
      expect((await verify(9)).body.error.code).toBe('PURCHASE_VERIFY_FAILED');
      await verify(10).expect(200);
      await verify(10).expect(409);
      expect((await list()).body.data.characters).toContainEqual(expect.objectContaining({ id: character.id, isOwned: true }));
      const summary = { nickname: 'fixture', profileJson: { likes: ['茶'], importantDates: { birthday: '0101' } } };
      const sync = '/api/v1/sync/' + userId;
      const updated = await api.post(sync).set('Authorization', auth).send(summary).expect(200);
      expect(updated.body.data).toEqual({ updatedAt: expect.any(Number) });
      await api.post(sync).set('Authorization', auth).send({ profileJson: { chat: ['ignored'] } }).expect(400);
      const saved = await api.get(sync).set('Authorization', auth).expect(200);
      expect(saved.body.data).toMatchObject(summary);
      expect(saved.body.data.updatedAt).toBe(updated.body.data.updatedAt);
      const noop = await api.post(sync).set('Authorization', auth).send({}).expect(200);
      expect(noop.body.data).toEqual(updated.body.data);
      const reread = await api.get(sync).set('Authorization', auth).expect(200);
      expect(reread.body.data).toEqual(saved.body.data);
      const again = await api.post('/api/v1/auth/device').send(device).expect(200);
      expect(again.body.data.userId).toBe(userId);
    } finally {
      await app.close();
    }
  });

  it('preserves the sync timestamp and ignores older or stale activity writes', async () => {
    const created = await prisma.user.create({
      data: { deviceId: randomUUID(), lastActive: new Date(0), updatedAt: new Date(1000) },
    });
    const where = { id: created.id };
    const seenAt = new Date(2000);
    expect(await recordActivity(prisma, created, seenAt)).toEqual({ count: 1 });
    expect(await recordActivity(prisma, created, new Date(1500))).toEqual({ count: 0 });
    expect(await prisma.user.findUniqueOrThrow({ where })).toEqual({ ...created, lastActive: seenAt });

    const updated = await prisma.user.update({ where, data: { nickname: 'updated', updatedAt: new Date(3000) } });
    expect(await recordActivity(prisma, created, new Date(4000))).toEqual({ count: 0 });
    expect(await prisma.user.findUniqueOrThrow({ where })).toEqual(updated);
  });

  it.each(['phone', 'apple'] as const)('keeps same-prefix %s accounts distinct and preserves legacy IDs', async kind => {
    const apple = new AppleService(prisma, jwt);
    // Only exercise persistence. Replace the identity provider at its existing boundary.
    jest.spyOn(apple, 'verifyIdentityToken').mockImplementation(async sub => ({
      iss: 'fixture', aud: 'fixture', exp: 60, iat: 0, sub,
    }));
    const login = (id: string) => kind === 'phone' ? service.phoneLogin(id) : apple.appleLogin(id);
    const prefix = randomUUID().slice(0, 8);
    const legacyId = prefix + '-legacy';
    const legacy = await prisma.user.create({
      data: { deviceId: kind + '_' + prefix, ...(kind === 'phone' ? { phone: legacyId } : { appleId: legacyId }) },
    });
    const first = await login(prefix + '-one');
    const second = await login(prefix + '-two');
    expect(first?.isNewUser).toBe(true);
    expect(second?.isNewUser).toBe(true);
    expect(first?.userId).not.toBe(second?.userId);
    const users = await prisma.user.findMany({ where: { id: { in: [first!.userId, second!.userId] } } });
    expect(new Set(users.map(user => user.deviceId)).size).toBe(2);
    for (const user of users) expect(user.deviceId).toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);
    expect(await login(prefix + '-one')).toMatchObject({ userId: first!.userId, isNewUser: false });
    expect(await login(legacyId)).toMatchObject({ userId: legacy.id, isNewUser: false });
    expect(await prisma.user.findUnique({ where: { id: legacy.id } })).toEqual(legacy);
  });

  it('resolves concurrent first registrations to the same device account', async () => {
    const request = { deviceId: randomUUID() };
    const [first, second] = await Promise.all([service.deviceRegister(request), service.deviceRegister(request)]);
    expect(first.userId).toBe(second.userId);
    expect(await prisma.user.count({ where: request })).toBe(1);
  });

  it.each(['new', 'pending'])('allows a single winning order for concurrent %s purchases', async state => {
    const purchases = new PurchasesService(prisma);
    const owner = await prisma.user.create({ data: { deviceId: randomUUID() } });
    const character = await prisma.character.create({
      data: { code: randomUUID(), name: 'fixture', description: '', price: 10, assetsUrl: '', systemPrompt: '' },
    });
    const user = { userId: owner.id, deviceId: owner.deviceId };
    const key = { userId: owner.id, characterId: character.id };
    if (state === 'pending') {
      await prisma.purchase.create({ data: { ...key, channel: 'fixture', amount: 0 } });
    }
    const orders = [10, 12].map(paidAmount => ({
      characterId: character.id, channel: 'alipay', channelOrderId: randomUUID(), paidAt: Date.now(), paidAmount,
    }));
    const results = await Promise.allSettled(orders.map(order => purchases.verifyPurchase(order, user)));
    expect(results.map(result => result.status).sort()).toEqual(['fulfilled', 'rejected']);
    const winner = results.findIndex(result => result.status === 'fulfilled');
    expect(results[1 - winner]).toMatchObject({ reason: expect.any(ConflictException) });
    const rows = await prisma.purchase.findMany({ where: key });
    expect(rows).toHaveLength(1);
    expect(rows[0]).toMatchObject({
      status: 'completed', amount: orders[winner].paidAmount, channelOrderId: orders[winner].channelOrderId,
    });
    await expect(purchases.verifyPurchase(orders[1 - winner], user)).rejects.toBeInstanceOf(ConflictException);
    expect(await prisma.purchase.findMany({ where: key })).toEqual(rows);
  });

  it('keeps one completed order when a simulated callback and verification overlap', async () => {
    const purchases = new PurchasesService(prisma);
    const owner = await prisma.user.create({ data: { deviceId: randomUUID() } });
    const character = await prisma.character.create({
      data: { code: randomUUID(), name: 'fixture', description: '', price: 10, assetsUrl: '', systemPrompt: '' },
    });
    const pending = await prisma.purchase.create({ data: {
      userId: owner.id, characterId: character.id, channelOrderId: randomUUID(), channel: 'wechat', amount: 10,
    } });
    const anotherOrder = { characterId: character.id, paidAmount: 15, paidAt: Date.now(), channel: 'alipay', channelOrderId: randomUUID() };
    const [verification, callback] = await Promise.allSettled([
      purchases.verifyPurchase(anotherOrder, { userId: owner.id, deviceId: owner.deviceId }),
      purchases.updatePurchaseByOrderId(pending.channelOrderId!, 'wechat', randomUUID()),
    ]);
    expect(callback.status).toBe('fulfilled');
    const row = await prisma.purchase.findUniqueOrThrow({ where: { id: pending.id } });
    if (verification.status === 'fulfilled') {
      expect(row).toMatchObject({ status: 'completed', channel: 'alipay', amount: 15, channelOrderId: anotherOrder.channelOrderId });
    } else {
      expect(verification.reason).toBeInstanceOf(ConflictException);
      expect(row).toMatchObject({ status: 'completed', channel: 'wechat', amount: 10, channelOrderId: pending.channelOrderId });
    }
    await purchases.updatePurchaseByOrderId(pending.channelOrderId!, 'wechat', randomUUID());
    expect(await prisma.purchase.findUnique({ where: { id: pending.id } })).toEqual(row);
  });

  async function fixture() {
    const source = await prisma.user.create({
      data: { deviceId: randomUUID(), profileJson: '{"likes":["茶"],"theme":"light"}' },
    });
    const destination = await prisma.user.create({
      data: { deviceId: randomUUID(), phone: randomUUID(), profileJson: '{"theme":"dark"}' },
    });
    const character = await prisma.character.create({
      data: { code: randomUUID(), name: 'fixture', description: '', price: 1, assetsUrl: '', systemPrompt: '' },
    });
    const purchase = await prisma.purchase.create({
      data: { userId: source.id, characterId: character.id, channel: 'test', amount: 1 },
    });
    const { token } = issueSession(jwt, { sub: destination.id, phone: destination.phone! });
    return { source, destination, token, purchase };
  }

  it('merges into the explicitly signed-in destination and keeps its preferences', async () => {
    const other = await prisma.user.create({ data: { deviceId: randomUUID(), phone: randomUUID() } });
    const { source, destination, token, purchase } = await fixture();
    const result = await service.mergeDeviceToPhone(source.id, source.deviceId, 'phone', token);
    expect(result.mergedUserId).toBe(destination.id);
    expect(result.purchaseCount).toBe(1);
    expect(JSON.parse(result.profileJson)).toEqual({ likes: ['茶'], theme: 'dark' });
    expect(await prisma.user.findUnique({ where: { id: source.id } })).toBeNull();
    expect(await prisma.user.findUnique({ where: { id: other.id } })).toEqual(other);
    expect(await prisma.purchase.findUnique({ where: { id: purchase.id } })).toMatchObject({ userId: destination.id });
  });

  it('preserves both accounts and purchases when ownership overlaps', async () => {
    const { source, destination, token, purchase } = await fixture();
    const existing = await prisma.purchase.create({
      data: { userId: destination.id, characterId: purchase.characterId, channel: 'test', amount: 1 },
    });
    await expect(service.mergeDeviceToPhone(source.id, source.deviceId, 'phone', token))
      .rejects.toThrow(ConflictException);
    for (const row of [source, destination]) {
      expect(await prisma.user.findUnique({ where: { id: row.id } })).toEqual(row);
    }
    for (const row of [purchase, existing]) {
      expect(await prisma.purchase.findUnique({ where: { id: row.id } })).toEqual(row);
    }
  });

  it('preserves the device when legacy profile JSON is not an object', async () => {
    const { source, token, purchase } = await fixture();
    await prisma.user.update({ where: { id: source.id }, data: { profileJson: 'null' } });
    await expect(service.mergeDeviceToPhone(source.id, source.deviceId, 'phone', token))
      .rejects.toThrow(ConflictException);
    expect(await prisma.purchase.findUnique({ where: { id: purchase.id } })).toEqual(purchase);
    expect((await prisma.user.findUnique({ where: { id: source.id } }))?.profileJson).toBe('null');
  });

  it('rolls back purchase and profile updates if finalizing the source fails', async () => {
    const { source, destination, token, purchase } = await fixture();
    // Exercise a failure after both updates, without replacing the real transaction.
    await prisma.$executeRaw`CREATE TRIGGER stop_delete BEFORE DELETE ON users BEGIN SELECT RAISE(ABORT, 'test rejection'); END`;
    try {
      await expect(service.mergeDeviceToPhone(source.id, source.deviceId, 'phone', token)).rejects.toThrow();
      expect(await prisma.purchase.findUnique({ where: { id: purchase.id } })).toEqual(purchase);
      expect(await prisma.user.findUnique({ where: { id: destination.id } })).toEqual(destination);
      expect(await prisma.user.findUnique({ where: { id: source.id } })).toEqual(source);
    } finally {
      await prisma.$executeRaw`DROP TRIGGER stop_delete`;
    }
  });

  it('rejects a mismatched login method or absent proof before moving records', async () => {
    const { source, token, purchase } = await fixture();
    await expect(service.mergeDeviceToPhone(source.id, source.deviceId, 'apple', token))
      .rejects.toThrow(ForbiddenException);
    await expect(service.mergeDeviceToPhone(source.id, source.deviceId, 'phone', ''))
      .rejects.toThrow(UnauthorizedException);
    expect(await prisma.purchase.findUnique({ where: { id: purchase.id } })).toEqual(purchase);
  });
});
