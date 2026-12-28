import { NestFactory } from '@nestjs/core';
import { Logger } from '@nestjs/common';
import { AppModule } from './app.module';
import { configureApi } from './configure-api';

async function bootstrap() {
  const app = await NestFactory.create(AppModule);
  configureApi(app);

  const port = parseInt(process.env.PORT ?? '3000', 10);
  const host = process.env.HOST || '127.0.0.1';
  await app.listen(port, host);
  Logger.log('Local demo running at ' + await app.getUrl() + '/api/v1', 'Bootstrap');
}

void bootstrap();
