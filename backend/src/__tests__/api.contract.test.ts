/**
 * api.contract.test.ts — API Contract Integration Tests
 *
 * Uses NestJS Test module + supertest to test the full
 * request/response cycle with fully mocked services — no DB needed.
 */

import { INestApplication } from '@nestjs/common';
import { JwtService } from '@nestjs/jwt';
import request from 'supertest';
import { Test } from '@nestjs/testing';
import { AppModule } from '../app.module';
import { configureApi } from '../configure-api';
import { PrismaService } from '../prisma/prisma.service';

// ------------------------------------------------------------------
// Helper utilities
// ------------------------------------------------------------------

function buildToken(jwtService: JwtService, userId: string, deviceId: string): string {
  return jwtService.sign({ sub: userId, deviceId });
}

const uuid = (n: number) => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`;

// ------------------------------------------------------------------
// Mock Prisma service (replaces @prisma/client at runtime)
// Stores jest mocks on globalThis so they survive across PrismaClient
// instantiations (PrismaService extends PrismaClient and creates a new
// PrismaClient per instance in some configurations).
// ------------------------------------------------------------------

// Access or create test-scoped mock functions on globalThis.
// This ensures the same mock functions are used regardless of how many
// times PrismaClient is instantiated during test setup.
const g = globalThis as any;
if (!g.__testMock__) {
  g.__testMock__ = {
    user: { findUnique: jest.fn(), create: jest.fn(), update: jest.fn(), updateMany: jest.fn() },
    character: { findMany: jest.fn(), findUnique: jest.fn() },
    purchase: { findUnique: jest.fn(), findMany: jest.fn(), create: jest.fn(), update: jest.fn() },
    $connect: jest.fn().mockResolvedValue(undefined),
    $disconnect: jest.fn().mockResolvedValue(undefined),
  };
}

// Replace @prisma/client so all PrismaClient instances return our mock
// (used by MockPrismaService via useFactory in tests)
jest.mock('@prisma/client', () => ({
  PrismaClient: jest.fn().mockImplementation(() => g.__testMock__),
}));

const mockPrismaShared = g.__testMock__;

// ------------------------------------------------------------------
// App factory for integration tests
// ------------------------------------------------------------------

// MockPrismaService class — MUST be defined before createStandaloneApp
// (class declarations are not hoisted unlike function declarations).
class MockPrismaService {
  get user()     { return g.__testMock__.user; }
  get character(){ return g.__testMock__.character; }
  get purchase() { return g.__testMock__.purchase; }
  $connect    = g.__testMock__.$connect;
  $disconnect = g.__testMock__.$disconnect;
}

async function createStandaloneApp() {
  // Reset global mocks before each app creation to ensure test isolation
  for (const entity of Object.values(g.__testMock__) as any[]) {
    if (typeof entity === 'object') {
      Object.values(entity).forEach((fn: any) => fn.mockReset?.());
    }
  }

  const moduleRef = await Test.createTestingModule({
    imports: [AppModule],
  })
    .overrideProvider(PrismaService)
    .useClass(MockPrismaService)
    .compile();

  const app = moduleRef.createNestApplication({ logger: false });

  configureApi(app);
  await app.listen(0, '127.0.0.1');
  return { app, mock: g.__testMock__ };
}

it('404 — uses NOT_FOUND for an unmatched API route without echoing the URL', async () => {
  const { app } = await createStandaloneApp();
  try {
    const response = await request(app.getHttpServer()).get('/api/v1?fixture=missing').expect(404);
    expect(response.body).toEqual({
      success: false,
      error: { code: 'NOT_FOUND', message: '请求的资源不存在' },
    });
  } finally {
    await app.close();
  }
});

// ==================================================================
// Test suite: Auth — POST /api/v1/auth/device
// ==================================================================

describe('POST /api/v1/auth/device', () => {
  let app: INestApplication;
  let jwtService: JwtService;
  const mockPrisma = mockPrismaShared;

  beforeAll(async () => {
    const result = await createStandaloneApp();
    app = result.app;
    jwtService = app.get<JwtService>(JwtService);
  });

  afterAll(async () => {
    if (app) await app.close();
  });

  afterEach(() => {
    for (const entity of Object.values(mockPrisma) as any[]) {
      Object.values(entity).forEach((fn: any) => fn.mockReset?.());
    }
  });

  it('200 — should register new device and return token', async () => {
    const deviceId = uuid(3);
    mockPrisma.user.findUnique.mockResolvedValue(null);
    mockPrisma.user.create.mockResolvedValue({
      id: 'new-user', deviceId, nickname: '宝宝',
      profileJson: '{}', createdAt: new Date(), updatedAt: new Date(),
    });

    const res = await request(app.getHttpServer())
      .post('/api/v1/auth/device')
      .send({ deviceId, clientVersion: '1.0.0', platform: 'android' })
      .expect(200);

    expect(res.body).toMatchObject({
      success: true,
      data: {
        token: expect.any(String),
        expiresAt: expect.any(Number),
        userId: 'new-user',
      },
    });
  });

  it('200 — should return existing user for duplicate deviceId', async () => {
    const deviceId = uuid(4);
    mockPrisma.user.findUnique.mockResolvedValue({
      id: 'existing-user', deviceId, nickname: '小鱼',
      profileJson: '{}', createdAt: new Date(), updatedAt: new Date(),
    });

    const res = await request(app.getHttpServer())
      .post('/api/v1/auth/device')
      .send({ deviceId, clientVersion: '2.0.0', platform: 'ios' })
      .expect(200);

    expect(res.body).toMatchObject({ success: true, data: { userId: 'existing-user' } });
    expect(mockPrisma.user.create).not.toHaveBeenCalled();
  });

  it('400 — should reject invalid UUID format', async () => {
    const res = await request(app.getHttpServer())
      .post('/api/v1/auth/device')
      .send({ deviceId: 'not-a-uuid', clientVersion: '1.0.0', platform: 'android' })
      .expect(400);

    expect(res.body).toMatchObject({ success: false, error: { code: 'VALIDATION_ERROR' } });
  });

  it('400 — should reject when deviceId is missing', async () => {
    const res = await request(app.getHttpServer())
      .post('/api/v1/auth/device')
      .send({ clientVersion: '1.0.0' })
      .expect(400);

    expect(res.body).toMatchObject({ success: false, error: { code: 'VALIDATION_ERROR' } });
  });

  it('400 — should reject extra fields (forbidNonWhitelisted)', async () => {
    const res = await request(app.getHttpServer())
      .post('/api/v1/auth/device')
      .send({ deviceId: uuid(5), clientVersion: '1.0.0', platform: 'android', _debug: true })
      .expect(400);

    expect(res.body.success).toBe(false);
  });
});

// ==================================================================
// Test suite: Characters — GET /api/v1/characters
// ==================================================================

describe('GET /api/v1/characters', () => {
  let app: INestApplication;
  let validToken: string;
  const mockPrisma = mockPrismaShared;

  const mockCharacters = [
    {
      id: uuid(10), code: 'gu_chen', name: '顾晨', description: '温柔学长',
      price: 5800, previewUrl: 'https://cdn.example.com/preview/gu_chen.png',
      assetsUrl: 'https://cdn.example.com/models/gu_chen.gguf',
      isActive: true, createdAt: new Date('2024-01-01'),
    },
    {
      id: uuid(11), code: 'lin_xin', name: '林欣', description: '元气少女',
      price: 6800, previewUrl: null,
      assetsUrl: 'https://cdn.example.com/models/lin_xin.gguf',
      isActive: true, createdAt: new Date('2024-02-01'),
    },
  ];

  beforeAll(async () => {
    const result = await createStandaloneApp();
    app = result.app;
    const jwtService = app.get<JwtService>(JwtService);
    validToken = buildToken(jwtService, uuid(1), 'device-test-001');
  });

  afterAll(async () => { if (app) await app.close(); });
  afterEach(() => {
    for (const entity of Object.values(mockPrisma) as any[]) {
      Object.values(entity).forEach((fn: any) => fn.mockReset?.());
    }
  });

  it('200 — should return active characters with correct isOwned flags', async () => {
    mockPrisma.character.findMany.mockResolvedValue(mockCharacters);
    mockPrisma.purchase.findMany.mockResolvedValue([{ characterId: mockCharacters[0].id }]);

    const res = await request(app.getHttpServer())
      .get('/api/v1/characters')
      .set('Authorization', `Bearer ${validToken}`)
      .expect(200);

    expect(res.body).toMatchObject({
      success: true,
      data: {
        characters: expect.arrayContaining([
          expect.objectContaining({ code: 'gu_chen', isOwned: true }),
          expect.objectContaining({ code: 'lin_xin', isOwned: false }),
        ]),
      },
    });
  });

  it('200 — should return empty list when no active characters', async () => {
    mockPrisma.character.findMany.mockResolvedValue([]);
    mockPrisma.purchase.findMany.mockResolvedValue([]);

    const res = await request(app.getHttpServer())
      .get('/api/v1/characters')
      .set('Authorization', `Bearer ${validToken}`)
      .expect(200);

    expect(res.body).toMatchObject({ success: true, data: { characters: [] } });
  });

  it('401 — should return 401 without Authorization header', async () => {
    const res = await request(app.getHttpServer())
      .get('/api/v1/characters')
      .expect(401);

    expect(res.body).toMatchObject({ success: false, error: { code: 'UNAUTHORIZED' } });
  });

  it('401 — should return 401 with malformed token', async () => {
    const res = await request(app.getHttpServer())
      .get('/api/v1/characters')
      .set('Authorization', 'Bearer malformed-or-expired-token')
      .expect(401);

    expect(res.body.success).toBe(false);
  });
});

// ==================================================================
// Test suite: Purchases — POST /purchase/verify + GET /purchases
// ==================================================================

describe('Purchase API Endpoints', () => {
  let app: INestApplication;
  let validToken: string;
  const mockPrisma = mockPrismaShared;

  const existingCharacter = {
    id: uuid(20), code: 'gu_chen', name: '顾晨', description: '温柔学长',
    price: 5800, assetsUrl: 'https://cdn.example.com/models/gu_chen.gguf',
    isActive: true,
  };

  beforeAll(async () => {
    const result = await createStandaloneApp();
    app = result.app;
    const jwtService = app.get<JwtService>(JwtService);
    validToken = buildToken(jwtService, uuid(1), 'device-test-001');
  });

  afterAll(async () => { if (app) await app.close(); });
  afterEach(() => {
    for (const entity of Object.values(mockPrisma) as any[]) {
      Object.values(entity).forEach((fn: any) => fn.mockReset?.());
    }
  });

  describe('POST /api/v1/purchase/verify', () => {
    it('200 — should verify purchase and return modelUrl', async () => {
      mockPrisma.character.findUnique.mockResolvedValue(existingCharacter);
      mockPrisma.purchase.findUnique.mockResolvedValue(null);
      mockPrisma.purchase.create.mockResolvedValue({
        id: 'purchase-new', status: 'completed',
        characterId: existingCharacter.id, userId: uuid(1), amount: 5800, paidAt: new Date(),
      });

      const res = await request(app.getHttpServer())
        .post('/api/v1/purchase/verify')
        .set('Authorization', `Bearer ${validToken}`)
        .send({
          characterId: existingCharacter.id,
          channel: 'alipay',
          channelOrderId: 'ali-order-001',
          paidAmount: 5800,
          paidAt: Date.now(),
        })
        .expect(200);

      expect(res.body).toMatchObject({
        success: true,
        data: {
          purchaseId: 'purchase-new',
          status: 'completed',
          modelUrl: existingCharacter.assetsUrl,
        },
      });
    });

    it('404 — should return CHARACTER_NOT_FOUND for unknown character', async () => {
      mockPrisma.character.findUnique.mockResolvedValue(null);

      const res = await request(app.getHttpServer())
        .post('/api/v1/purchase/verify')
        .set('Authorization', `Bearer ${validToken}`)
        .send({ characterId: uuid(99), channel: 'alipay', paidAmount: 5800, paidAt: Date.now() })
        .expect(404);

      expect(res.body).toMatchObject({ success: false, error: { code: 'CHARACTER_NOT_FOUND' } });
    });

    it('409 — should return ALREADY_PURCHASED for duplicate purchase', async () => {
      mockPrisma.character.findUnique.mockResolvedValue(existingCharacter);
      mockPrisma.purchase.findUnique.mockResolvedValue({ status: 'completed' });

      const res = await request(app.getHttpServer())
        .post('/api/v1/purchase/verify')
        .set('Authorization', `Bearer ${validToken}`)
        .send({ characterId: existingCharacter.id, channel: 'alipay', paidAmount: 5800, paidAt: Date.now() })
        .expect(409);

      expect(res.body).toMatchObject({ success: false, error: { code: 'ALREADY_PURCHASED' } });
    });

    it('422 — should return PURCHASE_VERIFY_FAILED for insufficient amount', async () => {
      mockPrisma.character.findUnique.mockResolvedValue(existingCharacter);
      mockPrisma.purchase.findUnique.mockResolvedValue(null);

      const res = await request(app.getHttpServer())
        .post('/api/v1/purchase/verify')
        .set('Authorization', `Bearer ${validToken}`)
        .send({ characterId: existingCharacter.id, channel: 'wechat', paidAmount: 1000, paidAt: Date.now() });

      expect(res.body).toMatchObject({ success: false, error: { code: 'PURCHASE_VERIFY_FAILED' } });
      expect(res.status).toBe(422);
      expect(mockPrisma.purchase.create).not.toHaveBeenCalled();
      expect(mockPrisma.purchase.update).not.toHaveBeenCalled();
    });

    it.each([{ paidAmount: 5800.5 }, { channel: 'unknown' }, { paidAt: 1e20 }])(
      '400 — rejects malformed purchase values %p with an Android-readable error',
      async invalid => {
        const res = await request(app.getHttpServer())
          .post('/api/v1/purchase/verify')
          .set('Authorization', `Bearer ${validToken}`)
          .send({ characterId: uuid(20), channel: 'wechat', paidAmount: 5800, paidAt: Date.now(), ...invalid })
          .expect(400);
        expect(res.body.error.message).toEqual(expect.any(String));
        expect(mockPrisma.purchase.create).not.toHaveBeenCalled();
        expect(mockPrisma.purchase.update).not.toHaveBeenCalled();
      },
    );

    it('400 — should reject missing required fields', async () => {
      const res = await request(app.getHttpServer())
        .post('/api/v1/purchase/verify')
        .set('Authorization', `Bearer ${validToken}`)
        .send({ characterId: uuid(20) })
        .expect(400);

      expect(res.body.success).toBe(false);
      expect(res.body.error.code).toBe('VALIDATION_ERROR');
    });
  });

  describe('GET /api/v1/purchases', () => {
    it('200 — should return empty array when no purchases', async () => {
      mockPrisma.purchase.findMany.mockResolvedValue([]);

      const res = await request(app.getHttpServer())
        .get('/api/v1/purchases')
        .set('Authorization', `Bearer ${validToken}`)
        .expect(200);

      expect(res.body).toMatchObject({ success: true, data: { purchases: [] } });
    });

    it('200 — should return purchase records with character info', async () => {
      mockPrisma.purchase.findMany.mockResolvedValue([
        {
          id: 'p1', characterId: uuid(20), paidAt: new Date('2024-06-01T10:00:00Z'),
          character: { id: uuid(20), code: 'gu_chen', name: '顾晨' },
        },
      ]);

      const res = await request(app.getHttpServer())
        .get('/api/v1/purchases')
        .set('Authorization', `Bearer ${validToken}`)
        .expect(200);

      expect(res.body).toMatchObject({
        success: true,
        data: {
          purchases: expect.arrayContaining([
            expect.objectContaining({
              characterId: uuid(20),
              characterCode: 'gu_chen',
              characterName: '顾晨',
              paidAt: expect.any(String),
            }),
          ]),
        },
      });
    });

    it('401 — should return 401 without token', async () => {
      const res = await request(app.getHttpServer())
        .get('/api/v1/purchases')
        .expect(401);

      expect(res.body.success).toBe(false);
    });
  });
});

// ==================================================================
// Test suite: Sync — GET /api/v1/sync/:userId + POST
// ==================================================================

describe('Sync API Endpoints', () => {
  let app: INestApplication;
  let validToken: string;
  let otherUserToken: string;
  const mockPrisma = mockPrismaShared;

  const testUserId = uuid(1);
  const mockUserRecord = {
    id: testUserId, nickname: '小鱼',
    profileJson: '{"likes":["奶茶"]}',
    createdAt: new Date(),
    updatedAt: new Date('2024-07-01T12:00:00Z'),
  };

  beforeAll(async () => {
    const result = await createStandaloneApp();
    app = result.app;
    const jwtService = app.get<JwtService>(JwtService);
    validToken = buildToken(jwtService, testUserId, 'device-test-001');
    otherUserToken = buildToken(jwtService, uuid(2), 'device-test-002');
  });

  afterAll(async () => { if (app) await app.close(); });
  afterEach(() => {
    for (const entity of Object.values(mockPrisma) as any[]) {
      Object.values(entity).forEach((fn: any) => fn.mockReset?.());
    }
  });

  describe('GET /api/v1/sync/:userId', () => {
    it('200 — should return profile when JWT userId matches param', async () => {
      mockPrisma.user.findUnique.mockResolvedValue(mockUserRecord);

      const res = await request(app.getHttpServer())
        .get(`/api/v1/sync/${testUserId}`)
        .set('Authorization', `Bearer ${validToken}`)
        .expect(200);

      expect(res.body).toMatchObject({
        success: true,
        data: {
          nickname: '小鱼',
          profileJson: { likes: ['奶茶'] },
          keyEvents: [],
          updatedAt: expect.any(Number),
        },
      });
    });

    it('403 — should return FORBIDDEN when JWT userId !== :userId', async () => {
      const res = await request(app.getHttpServer())
        .get(`/api/v1/sync/${testUserId}`)
        .set('Authorization', `Bearer ${otherUserToken}`)
        .expect(403);

      expect(res.body).toMatchObject({
        success: false,
        error: { code: 'UNAUTHORIZED' },
      });
    });

    it('404 — should return USER_NOT_FOUND when user does not exist', async () => {
      mockPrisma.user.findUnique.mockResolvedValue(null);

      const res = await request(app.getHttpServer())
        .get(`/api/v1/sync/${testUserId}`)
        .set('Authorization', `Bearer ${validToken}`)
        .expect(404);

      expect(res.body).toMatchObject({
        success: false,
        error: { code: 'USER_NOT_FOUND' },
      });
    });
  });

  describe('POST /api/v1/sync/:userId', () => {
    it.each([
      { chatHistory: ['private'] },
      { affectionLevel: 12 },
      { likes: [{ message: 'private' }] },
      { importantDates: { birthday: { text: 'private' } } },
    ])('400 — rejects non-summary profile fields %p before persistence', async profileJson => {
      const res = await request(app.getHttpServer())
        .post(`/api/v1/sync/${testUserId}`)
        .set('Authorization', `Bearer ${validToken}`)
        .send({ profileJson })
        .expect(400);
      expect(res.body.error.message).toEqual(expect.any(String));
      expect(res.body.error.message).not.toContain('private');
      expect(mockPrisma.user.update).not.toHaveBeenCalledWith(expect.objectContaining({
        data: expect.objectContaining({ profileJson: expect.anything() }),
      }));
    });

    it('200 — accepts structured profile fields from Android', async () => {
      const profileJson = { likes: ['tea'], dislikes: null, currentMood: 'neutral', importantDates: { birthday: '0312' } };
      mockPrisma.user.findUnique.mockResolvedValue(mockUserRecord);
      mockPrisma.user.update.mockResolvedValue(mockUserRecord);
      await request(app.getHttpServer())
        .post(`/api/v1/sync/${testUserId}`)
        .set('Authorization', `Bearer ${validToken}`)
        .send({ profileJson })
        .expect(200);
      expect(mockPrisma.user.update).toHaveBeenCalledWith({
        where: { id: testUserId }, data: { profileJson: JSON.stringify(profileJson) },
      });
    });

    it('200 — should update nickname and profileJson', async () => {
      const updatedUser = {
        ...mockUserRecord,
        nickname: '新昵称',
        profileJson: '{"theme":"dark"}',
        updatedAt: new Date('2024-08-01'),
      };

      mockPrisma.user.findUnique.mockResolvedValue(mockUserRecord);
      mockPrisma.user.update.mockResolvedValue(updatedUser);

      const res = await request(app.getHttpServer())
        .post(`/api/v1/sync/${testUserId}`)
        .set('Authorization', `Bearer ${validToken}`)
        .send({ nickname: '新昵称', profileJson: { theme: 'dark' } })
        .expect(200);

      expect(res.body).toMatchObject({
        success: true,
        data: { updatedAt: expect.any(Number) },
      });
      expect(mockPrisma.user.update).toHaveBeenCalledWith({
        where: { id: testUserId },
        data: { nickname: '新昵称', profileJson: '{"theme":"dark"}' },
      });
    });

    it('200 — should return success when body is empty (no-op)', async () => {
      mockPrisma.user.findUnique.mockResolvedValue(mockUserRecord);

      const res = await request(app.getHttpServer())
        .post(`/api/v1/sync/${testUserId}`)
        .set('Authorization', `Bearer ${validToken}`)
        .send({})
        .expect(200);

      expect(res.body).toMatchObject({ success: true, data: { updatedAt: mockUserRecord.updatedAt.getTime() } });
      expect(mockPrisma.user.update).not.toHaveBeenCalled();
      expect(mockPrisma.user.updateMany).toHaveBeenCalledWith({
        where: { id: testUserId, updatedAt: mockUserRecord.updatedAt, lastActive: { lt: expect.any(Date) } },
        data: { lastActive: expect.any(Date), updatedAt: mockUserRecord.updatedAt },
      });
    });

    it('403 — should return FORBIDDEN when JWT userId !== :userId', async () => {
      const res = await request(app.getHttpServer())
        .post(`/api/v1/sync/${testUserId}`)
        .set('Authorization', `Bearer ${otherUserToken}`)
        .send({ nickname: '恶意昵称' })
        .expect(403);

      expect(res.body).toMatchObject({
        success: false,
        error: { code: 'UNAUTHORIZED' },
      });
    });

    it('404 — should return USER_NOT_FOUND when user does not exist', async () => {
      mockPrisma.user.findUnique.mockResolvedValue(null);

      const res = await request(app.getHttpServer())
        .post(`/api/v1/sync/${testUserId}`)
        .set('Authorization', `Bearer ${validToken}`)
        .send({ nickname: '新昵称' })
        .expect(404);

      expect(res.body).toMatchObject({
        success: false,
        error: { code: 'USER_NOT_FOUND' },
      });
    });
  });
});
