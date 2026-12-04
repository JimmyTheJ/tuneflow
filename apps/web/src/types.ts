export type PermissionName =
  | "system_admin"
  | "manage_households"
  | "manage_household_members"
  | "manage_parental_controls"
  | "manage_role_profiles"
  | "set_parent_pin"
  | "subject_to_parental_controls";

export type RoleProfileSummary = {
  id: number;
  name: string;
  slug?: string | null;
  is_global: boolean;
};

export type RoleProfile = RoleProfileSummary & {
  owner_household_id: number;
  owner_household_name: string;
  is_public: boolean;
  is_editable: boolean;
  permissions: PermissionName[];
  created_at: string;
};

export type Household = {
  id: number;
  name: string;
  slug: string;
  is_system: boolean;
  member_count: number;
  created_at: string;
};

export type HouseholdPublic = {
  slug: string;
  name: string;
};

export type User = {
  id: number;
  username: string;
  display_name: string;
  household_id?: number | null;
  household_name?: string | null;
  household_slug?: string | null;
  is_root_admin: boolean;
  is_active: boolean;
  role_profiles: RoleProfileSummary[];
  permissions: PermissionName[];
  deleted_at?: string | null;
  created_at: string;
};

export type Track = {
  video_id: string;
  title: string;
  artist?: string | null;
  album?: string | null;
  album_id?: string | null;
  album_artist?: string | null;
  disc_number?: number | null;
  track_number?: number | null;
  thumbnail_url?: string | null;
  duration_sec?: number | null;
  blocked_reason?: string | null;
  source_title?: string | null;
  short_description?: string | null;
  channel_id?: string | null;
  version_label?: string | null;
};

export type LibraryArtist = {
  id: string;
  name: string;
  track_count: number;
  album_count: number;
  item_id: string;
};

export type LibraryAlbum = {
  id: string;
  title: string;
  artist: string;
  track_count: number;
  item_id: string;
};

export type SearchPlayOnSelect = "all_results" | "single_track";

export type SearchOptions = {
  max_per_song: number | null;
  hide_covers: boolean;
  hide_loops: boolean;
  results_per_page: number;
  version_preference: "auto" | "studio" | "live" | "any";
  /** When selecting a search result, start a queue from all loaded results or only that track. */
  play_on_select: SearchPlayOnSelect;
};

export type SearchExplanation = {
  messages: string[];
};

export type SearchResultGroup = {
  group_key: string;
  primary: Track;
  alternates: Track[];
  total_versions: number;
};

export type SearchResultsPage = {
  groups: SearchResultGroup[];
  artists: ArtistSearchHit[];
  next_page: string | null;
  effective_options: SearchOptions;
  explanation: SearchExplanation | null;
  search_advanced_hidden: boolean;
};

export type HouseholdSearchSettings = {
  search_defaults: SearchOptions;
};

export type UserChannelPin = {
  id: number;
  artist_key: string;
  channel_name: string;
  created_at: string;
};

export type ArtistSearchHit = {
  mbid: string;
  name: string;
  type?: string | null;
  score: number;
  disambiguation?: string | null;
  image_url?: string | null;
};

export type ReleaseSummary = {
  mbid: string;
  title: string;
  release_type: string;
  release_date?: string | null;
  cover_url?: string | null;
  track_count?: number | null;
};

export type CatalogTrack = {
  position: number;
  title: string;
  recording_mbid?: string | null;
  duration_ms?: number | null;
  artist_name?: string | null;
  video_id?: string | null;
  thumbnail_url?: string | null;
  duration_sec?: number | null;
  blocked_reason?: string | null;
  resolved: boolean;
};

export type ArtistDetail = {
  mbid: string;
  name: string;
  type?: string | null;
  disambiguation?: string | null;
  image_url?: string | null;
  albums: ReleaseSummary[];
  eps: ReleaseSummary[];
  singles: ReleaseSummary[];
};

export type ArtistStreamEvent =
  | {
      event: "profile";
      data: Pick<ArtistDetail, "mbid" | "name" | "type" | "disambiguation" | "image_url">;
    }
  | {
      event: "chunk";
      data: Pick<ArtistDetail, "albums" | "eps" | "singles">;
    }
  | { event: "done"; data: { image_url?: string | null } }
  | { event: "error"; data: { message: string } };

export type AlbumDetail = {
  mbid: string;
  title: string;
  artist_name: string;
  artist_mbid?: string | null;
  release_date?: string | null;
  release_type?: string | null;
  cover_url?: string | null;
  tracks: CatalogTrack[];
};

export type AlbumResolveResult = {
  tracks: CatalogTrack[];
};

export type PlaylistVisibility = "private" | "household";
export type PlaylistSourceType = "manual" | "youtube" | "spotify";
export type MatchStatus = "pending" | "matched" | "unmatched";

export type AudioTrim = { revision: string; start_cs: number; end_cs: number };
export type AudioTrimEditor = {
  duration_cs: number;
  original_audio_url: string;
  trim_audio_url?: string;
  trim: AudioTrim | null;
};
export type CachedAudioTrim = AudioTrim & {
  video_id: string;
  title: string | null;
  artist: string | null;
  original_duration_cs: number;
  file_size_bytes: number;
  updated_at: string;
  updated_by_username: string | null;
};

export type PlaylistMatchSummary = {
  matched: number;
  unmatched: number;
  pending: number;
};

export type Playlist = {
  id: number;
  name: string;
  description?: string | null;
  visibility?: PlaylistVisibility;
  source_type?: PlaylistSourceType;
  source_url?: string | null;
  owner_id?: number | null;
  owner_display_name?: string | null;
  is_owner?: boolean;
  can_manage?: boolean;
  created_at: string;
  updated_at: string;
  track_count: number;
  match_summary?: PlaylistMatchSummary | null;
};

export type PlaylistTrack = {
  id: number;
  position: number;
  added_at: string;
  video_id?: string | null;
  title: string;
  artist?: string | null;
  thumbnail_url?: string | null;
  duration_sec?: number | null;
  match_status?: MatchStatus;
  match_score?: number | null;
  source_title?: string | null;
  source_artist?: string | null;
  source_duration_ms?: number | null;
  source_spotify_id?: string | null;
};

export type PlaylistDetail = Playlist & {
  tracks: PlaylistTrack[];
};

export type ImportJob = {
  id: number;
  provider: "youtube" | "spotify";
  status: "queued" | "running" | "completed" | "failed" | "cancelled";
  source_url?: string | null;
  source_external_id?: string | null;
  requested_name?: string | null;
  visibility: PlaylistVisibility;
  progress_done: number;
  progress_total: number;
  message?: string | null;
  error?: string | null;
  result_playlist_id?: number | null;
  created_at: string;
  updated_at: string;
  finished_at?: string | null;
};

export type ImportProvidersStatus = {
  youtube: boolean;
  spotify: boolean;
};

export type DeletedPlaylist = {
  id: number;
  name: string;
  description?: string | null;
  track_count: number;
  deleted_at: string;
  deleted_by_display_name?: string | null;
  owner_id: number;
  owner_display_name: string;
  owner_username: string;
  expires_at?: string | null;
};

export type StreamSelection = {
  video: boolean;
  audio: boolean;
};

export type StreamInfo = Track & {
  audio_url: string;
  original_audio_url?: string;
  audio_version?: string;
  video_url?: string | null;
  mime_type?: string;
  video_mime_type?: string | null;
  has_video?: boolean;
  playable_video_id?: string | null;
  normalization_gain_db?: number | null;
};

export type NormalizationSettings = {
  enabled: boolean;
  target_lufs: number;
};

export type PlayHistoryEntry = Track & {
  id: number;
  listened_sec?: number | null;
  played_at: string;
};

export type LikeEntry = Track & { id: number; liked_at: string };

export type TokenResponse = {
  access_token: string;
  token_type: string;
  user: User;
};

export type SetupStatus = { needs_setup: boolean };

export type ParentalSettings = {
  child_user_id: number;
  block_explicit: boolean;
  search_enabled: boolean;
  max_daily_minutes: number | null;
  allowed_start_hour: number;
  allowed_end_hour: number;
  blocked_keywords: string[];
  blocked_video_ids: string[];
  search_advanced_hidden: boolean;
  search_locked: boolean;
  search_max_versions_ceiling: number | null;
  search_force_clean: boolean;
  updated_at: string;
};

export type ChildProfile = { user: User; settings: ParentalSettings };

export type ChildUsageToday = {
  child_user_id: number;
  listened_minutes_today: number;
  max_daily_minutes: number | null;
  remaining_minutes: number | null;
};

export type ParentPinStatus = { has_pin: boolean };
export type ParentPinEnforced = { enforced: boolean };

export type LlmStatus = {
  enabled: boolean;
  configured: boolean;
  reachable: boolean;
  base_url: string;
  model: string;
  detail?: string | null;
};

export type AiSuggestion = { query: string; reason: string; tracks: Track[] };
export type AiRecommendations = { summary: string; suggestions: AiSuggestion[] };
export type AiInsights = {
  summary: string;
  top_artists: string[];
  listening_patterns: string[];
  recommendations: string[];
};

export type ScrobblerProviderInfo = {
  id: string;
  name: string;
};

export type ScrobblerConnectionStatus = {
  provider: string;
  configured: boolean;
  linked: boolean;
  username?: string | null;
  scrobbling_enabled: boolean;
  linked_at?: string | null;
  delivery?: { pending_count: number; last_success_at: string | null; last_error: string | null };
};

export type ScrobblerLinkStart = {
  token: string;
  authorize_url: string;
};

export type ScrobblerConnection = {
  provider: string;
  username: string;
  scrobbling_enabled: boolean;
  linked_at: string;
};

export type CacheSettings = {
  cache_enabled: boolean;
  cache_retention_days: number | null;
  cache_refresh_days: number;
  cache_max_size_mb: number | null;
  cache_cleanup_interval_hours: number;
  catalog_cache_retention_days: number | null;
  catalog_cache_max_size_mb: number | null;
  playlist_retention_days: number;
  updated_at: string;
};

export type CatalogCacheStats = {
  entry_count: number;
  total_size_bytes: number;
  artist_count: number;
  album_count: number;
  track_resolve_count: number;
  api_response_count: number;
  oldest_cached_at: string | null;
  newest_cached_at: string | null;
};

export type CacheStats = {
  entry_count: number;
  total_size_bytes: number;
  oldest_accessed_at: string | null;
  newest_accessed_at: string | null;
  unique_users: number;
  catalog: CatalogCacheStats;
};

export type CacheAccessUser = {
  user_id: number;
  username: string;
  display_name: string;
  first_accessed_at: string;
  last_accessed_at: string;
};

export type CacheEntry = {
  video_id: string;
  has_saved_trim?: boolean;
  title: string | null;
  artist: string | null;
  file_size_bytes: number;
  mime_type: string;
  cached_at: string;
  last_accessed_at: string;
  cached_by_user_id: number | null;
  cached_by_username: string | null;
  access_count: number;
  users: CacheAccessUser[];
};

export type CachePurgeResult = {
  deleted_entries: number;
  freed_bytes: number;
};

export type EqBand = {
  freq: number;
  gainDb: number;
};

export type EqProfile = {
  id: number;
  name: string;
  bands: EqBand[];
  preamp_db: number;
  is_default: boolean;
  created_at: string;
  updated_at: string;
};

export type EqAssignment = {
  eq_profile_id: number | null;
  profile: EqProfile | null;
};

export type EqBulkTrackResult = {
  updated: number;
  cleared: number;
};

export type EqResolveResult = {
  profile: EqProfile | null;
  source: string;
};

export type QueueSource = {
  type: "playlist";
  id: number;
};

export type EqCurve = {
  bands: EqBand[];
  preampDb: number;
};
