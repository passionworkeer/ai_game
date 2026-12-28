import { IsString, IsOptional, IsObject, ValidateBy } from 'class-validator';

/** Only accept structured summaries at the HTTP boundary. Keep the two fields
 * used by older clients, without accepting arbitrary chat or score objects. */
function isProfileSummary(value: unknown): boolean {
  if (typeof value !== 'object' || value === null || Array.isArray(value)) return false;
  return Object.entries(value).every(([key, item]) => {
    switch (key) {
      case 'likes':
      case 'dislikes':
        return item === null || (Array.isArray(item) && item.every(entry => typeof entry === 'string'));
      case 'currentMood':
      case 'mood':
      case 'theme':
        return item === null || typeof item === 'string';
      case 'importantDates':
        return item === null || (typeof item === 'object' && !Array.isArray(item) &&
          Object.values(item).every(date => typeof date === 'string'));
      default:
        return false;
    }
  });
}

export class SyncProfileDto {
  @IsString()
  @IsOptional()
  nickname?: string;

  @IsObject()
  @IsOptional()
  @ValidateBy({
    name: 'isProfileSummary',
    validator: {
      validate: isProfileSummary,
      defaultMessage: () => 'profileJson must contain only structured profile fields',
    },
  })
  profileJson?: Record<string, unknown>;
}
