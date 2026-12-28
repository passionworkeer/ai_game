import {
  IsString,
  IsUUID,
  IsInt,
  IsIn,
  Max,
  IsOptional,
  Min,
} from 'class-validator';

export class VerifyPurchaseDto {
  @IsUUID('4', { message: 'characterId must be a valid UUID v4' })
  characterId!: string;

  @IsIn(['wechat', 'alipay', 'apple'])
  channel!: string; // alipay | wechat | apple

  @IsString()
  @IsOptional()
  channelOrderId?: string;

  @IsInt()
  @Min(0)
  @Max(2147483647)
  paidAmount!: number; // 单位：分

  @IsInt()
  @Min(0)
  @Max(8640000000000000)
  paidAt!: number; // unix timestamp ms

  // Phase 1 简化：signature 不校验，但留好扩展点
  @IsString()
  @IsOptional()
  signature?: string;
}
