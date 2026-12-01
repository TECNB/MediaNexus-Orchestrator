# Quark anime ingest contract

## User-approved scope
- Add Quark anime search and ingest using the existing anime TV catalog and season selection.
- Keep ANIME distinct from SERIES throughout ingestion, task-center filtering/detail/retry and SmartStrm dispatch.
- QAS `animeRootPath` is writable under settings, labelled 动漫根目录; application default comes only from `MEDIANEXUS_QAS_ANIME_ROOT_PATH:/Anime`.
- SmartStrm task is `Quark-Anime`, displayed as 夸克 · 动漫. Keep the shared QuarkTV storage/source marker, deletion parser and MediaLibrarySync unchanged.
- Deployment migration and adding the output to the existing Emby Anime library belong to the main agent, not this checkout task. No production operations or commits.

## HTTP contract
All ingest routes are POST under `/api/v1/quark-ingest/anime` and return the existing `ApiResponse<T>` envelope:
- `/tasks`: SeriesQuarkIngestRequest -> QuarkIngestTaskResponse.
- `/preview`: SeriesQuarkIngestRequest -> QuarkIngestPreviewResponse.
- `/tree-preview`, `/plan-preview`: QuarkMultiSourceRequest -> QuarkMultiSourcePreviewResponse.
- `/batch-tasks`: QuarkMultiSourceRequest -> QuarkMultiSourceTaskResponse.

Single-season JSON: `share_url`, `title`, optional `original_title`, required `season_number` >= 1, optional TV `tmdb_id`. The route, not a request media_type field, selects ANIME. Paths use `/Anime/{title}/Season NN`; a missing anime root fails instead of using /TV.
Multi-source JSON is unchanged: `share_url`, `title`, optional `original_title`, `tmdb_id`, `preview_id`, `follow_updates_enabled`, `sources`, `source_type`. Obtain preview_id/candidate IDs from tree-preview, submit selections to plan-preview before batch-tasks. Preserve tree/session/fingerprint, conflicts, unknown-file and duplicate-task checks. Anime sessions cannot be used on series routes.
Task center GET `/api/v1/task-center/quark-ingest/tasks?product_type=ANIME` keeps ANIME; detail keeps product_type=ANIME; existing retry uses the stored media type and save path.
Search remains POST `/api/v1/resources/quark/releases/search`, request `media_type` accepts ANIME in addition to existing MOVIE/SERIES/VARIETY. ANIME requires `season_number`; TV is a catalog type, not an accepted PanSou media_type. Existing SERIES callers remain supported. Search never creates ingest tasks.
ANIME 在线上启用 SmartStrm 时使用原生任务 Quark-Anime，由既有 SmartStrmGeneration 完成观察器等待生成结束后按具体 STRM 路径通知 Emby；没有注入观察器的既有兼容客户端仍保留 qas_strm 回调。其它类型保持现有回调路由。原生动漫只允许 QuarkTV 存储的 /Anime 根及子目录，拒绝相对跳转。

## Verification
Run only scoped methods/classes on Java 17. Cover independent anime root and no TV fallback, season plan persistence, multi-source plan/session isolation, search validation, webhook dispatch, Chinese monitor label, task center list/detail/retry. Do not run the full suite or contact real upstream services.
