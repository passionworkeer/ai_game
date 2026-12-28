import {
  ExceptionFilter,
  Catch,
  ArgumentsHost,
  HttpException,
  HttpStatus,
  Logger,
} from '@nestjs/common';
import { Request, Response } from 'express';
import { ErrorCodes } from '../types';

@Catch()
export class HttpExceptionFilter implements ExceptionFilter {
  private readonly logger = new Logger(HttpExceptionFilter.name);

  catch(exception: unknown, host: ArgumentsHost) {
    const ctx = host.switchToHttp();
    const response = ctx.getResponse<Response>();
    const request = ctx.getRequest<Request>();

    let status: number = HttpStatus.INTERNAL_SERVER_ERROR;
    let code: string = ErrorCodes.INTERNAL_ERROR;
    let message = 'Internal server error';

    if (exception instanceof HttpException) {
      status = exception.getStatus();
      const res = exception.getResponse();

      if (typeof res === 'object' && res !== null) {
        const resObj = res as Record<string, unknown>;
        code = (resObj['code'] as string) || this.getCodeFromStatus(status);
        const detail = resObj.message;
        if (typeof detail === 'string') message = detail;
        else if (Array.isArray(detail)) message = detail.join(', ');
        else message = exception.message;
      } else {
        code = this.getCodeFromStatus(status);
        message = exception.message;
      }
    }

    // Nest's unmatched-route text includes the request path and query.
    // Domain exceptions already supply their own resource-specific codes.
    if (status === HttpStatus.NOT_FOUND && code === ErrorCodes.NOT_FOUND) {
      message = '请求的资源不存在';
    }

    // The Android envelope expects a string. Keep raw paths, query parameters
    // and internal exception text out of logs and client responses.
    this.logger.error(`${request.method} -> ${status} [${code}]`);

    response.status(status).json({
      success: false,
      error: {
        code,
        message,
      },
    });
  }

  private getCodeFromStatus(status: number): string {
    switch (status) {
      case 400:
        return ErrorCodes.VALIDATION_ERROR;
      case 401:
        return ErrorCodes.UNAUTHORIZED;
      case 403:
        return 'FORBIDDEN';
      case 404:
        return ErrorCodes.NOT_FOUND;
      case 409:
        return ErrorCodes.ALREADY_PURCHASED;
      case 422:
        return ErrorCodes.PURCHASE_VERIFY_FAILED;
      default:
        return ErrorCodes.INTERNAL_ERROR;
    }
  }
}
