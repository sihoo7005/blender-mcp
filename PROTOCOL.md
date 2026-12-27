# v0.3.1 프로토콜 및 보안 경계

기존 네 도구와 인증 릴레이는 이전에 로컬 및 일부 실기기 연결 검증을 받았습니다. 범용 MCP 초안은 로컬 통합 테스트 및 Oracle localhost 도구 발견 검증 후 배포되었다. ChatGPT 개인 플러그인의 도구 발견과 기기 2의 이미지 반환은 확인했으며 일반 파일 전달은 미검증이다. MCP 경로를 외부 Caddy로 노출하지 않는다. 배포 검토는 [relay/DEPLOY.md](relay/DEPLOY.md)를 참고합니다.

- 서버는 `127.0.0.1:18777` 단일 워커. MCP `/mcp`는 로컬 터널 전용이며 별도 `X-Blender-Relay-Auth` 비밀 헤더가 필요합니다. **Caddy는 MCP를 절대 프록시하지 않습니다.** 동일 호스트의 다른 프로세스가 포트에 접근할 수 있으므로 이 헤더와 로컬 파일 권한을 유지합니다.
- 기기 공개 경로는 Caddy에서 `/blender-mcp/pair`, `/blender-mcp/ws`만 각각 서버의 `/pair`, `/ws`로 전달합니다. Android는 HTTPS/WSS만 사용하고 인증서 검증을 유지합니다.
- `POST /pair` 본문 `{"code":"<일회용 코드>"}`. 관리자가 발급한 20자 코드의 SHA-256과 5분 만료가 DB에 저장됩니다. 성공 시 응답 `{"token":"<256-bit token>"}`을 한 번만 반환하며 서버에는 그 SHA-256만 저장합니다. 최대 16개 기기를 등록할 수 있으며 기존 등록은 유지됩니다. 앱은 토큰을 Android Keystore AES-GCM으로 암호화해 내부 설정에 저장합니다. 페어링 제한은 단일 프로세스 기준 전체 10회/분이며 재시작하면 초기화됩니다.
- `GET /ws` WebSocket은 `Authorization: Bearer <token>` 필수, 서로 다른 등록 기기는 동시에 연결되며 기기당 연결 하나만 허용됩니다. 인증에 성공했으나 기존 연결이 남은 경우 409로 재시도를 유도합니다. 거부 응답을 지원하지 않는 서버에서는 WebSocket 종료 코드 1013을 사용합니다. 취소된 기기는 최대 약 3초 내 연결이 종료되고, 명령 호출에서도 폐기 여부를 재확인합니다. 백그라운드 연결 유지가 켜져 있고 서비스 시작에 성공하면 화면을 닫아도 자동 재연결합니다. 재시도 간격은 최대 60초이며 세션 만료 시간은 없습니다. 네트워크 재연결 시 이전 명령은 재전송하지 않습니다.
- MCP 도구: `get_scene {}`, `create_object {"primitive":"CUBE"|"SPHERE"}`, `delete_object {"object_id":"..."}`, `set_transform {"object_id":"...","position":[x,y,z],"rotation":[x,y,z],"scale":[x,y,z]}`. 기기는 유한한 수와 크기 양수 등을 검증합니다. 각 요청은 40초 기한과 무작위 ID가 있고 응답에 ID가 포함됩니다. 회전은 도입니다.
- 서버 → 기기: `{"id":"...","deadline_ms":<epoch ms>,"command":"get_scene","params":{}}`. 응답: `{"id":"...","ok":true,"scene":{"version":1,"objects":[]}}` 또는 `{"id":"...","ok":false,"error":"..."}`. v0.20.3부터 최근 응답 256개와 중복 방지용 요청 ID 최대 4,096개를 별도로 관리합니다. 한도에 도달하면 기한이 지난 ID를 정리하고, 여전히 가득 찬 경우 새 요청에만 too_many_requests를 반환합니다. 요청은 기기당 최대 8개·전체 최대 16개이며 WebSocket은 32 KiB입니다.
- Android는 메인 스레드에서 실행하고 인증된 원격 삭제는 승인 창 없이 처리하며 실행 취소할 수 있습니다. 시간 초과·응답 유실 시 결과가 불확실할 수 있어 장면을 조회해 확인해야 합니다. 기기 시계가 정확해야 합니다. 큐나 재실행은 없습니다.
- 각 성공 응답에 장면 메타데이터 전체를 포함합니다. 메쉬·영상은 보내지 않습니다. 큰 장면은 32 KiB 제한에 걸릴 수 있습니다. 재연결 이후의 중복 방지와 동시 편집 충돌 제어는 아직 없습니다.

## 로컬 검증

MCP SDK 2.3.0, Starlette, Uvicorn, websockets, httpx/httpx2가 설치된 Python 환경에서 `python -m unittest relay.test_local -v`. 임시 DB 및 임시 키를 사용하며 실기기·TLS·ChatGPT는 검증하지 않습니다.

## v0.7 메시 응답의 제한

기존 네 도구 이름과 입력은 그대로입니다. 임의 메시 객체는 장면 응답에서 `primitive: "MESH"`와 `meshId`로 표시되며 정점·인덱스 배열은 포함하지 않습니다. 따라서 이 응답은 저장용 메시 장면 전체가 아니며 구버전 소비자가 새 객체 유형을 처리할 수 있을지는 별도 확인해야 합니다. v0.8부터 개발용 `execute_scripts`에서 메시 생성을 지원합니다. 앱 내부 저장 파일의 메시 장면 버전은 2이며 기존 버전 1은 계속 읽습니다.

## 범용 MCP 인터페이스 v0.2 초안

**상태:** 로컬 통합 테스트 후 Oracle 릴레이에 배포했으며 localhost에서 15개 도구 발견을 확인했다. 사용자가 ChatGPT 개인 플러그인의 새 도구 발견을 확인했다. 기존 네 도구의 이름, 입력, 응답과 페어링·인증 코드는 변경하지 않는다. 위 기존 프로토콜과 별도의 초안이며, 향후 앱/호스트 제약 확인 후 변경될 수 있다.

### 공통 요청

각 도구의 선택적 `request` 객체는 다음 형식이다. 생략한 `action`은 아래 표의 기본 동작, 생략한 `params`는 빈 객체다. 모르는 최상위 필드와 잘못된 타입은 `invalid_request`다. 사용 불가능한 기능은 안전을 위해 무시하지 않고 `unsupported`를 반환한다.

```json
{"request":{"action":"list","params":{"primitive":"CUBE","offset":0},"limit":25}}
```

| 필드 | 의미와 현재 상태 |
| --- | --- |
| `action` | 소문자 영숫자/밑줄의 동작 이름. 미구현 동작은 거절한다. |
| `params` | 동작별 객체. 구현된 동작은 알려지지 않은 매개변수를 거절한다. |
| `limit` | 선택적 정수 1~50. 현재 `query_scene.list`만 지원한다. |
| `cursor` | 향후 불투명한 페이지 토큰. 현재 입력 시 `unsupported`. |
| `operation_id` | `execute_scripts` 변경 요청에서 선택적으로 지원한다. 기기별 1~128자 키로 7일/최대 32건 저장하며 동일 payload 재요청은 저장 결과를 돌려주고 다른 payload는 충돌 처리한다. 자동 재실행은 하지 않는다. |
| `expected_revision` | 향후 변경 요청의 예상 장면 리비전. 현재 입력 시 `unsupported`이며 충돌 감지는 제공되지 않는다. |

`query_scene`의 이전 로컬 초안 `{"offset":0,"limit":25,"primitive":"CUBE"}`도 `list`로 해석한다. 이 형식은 운영에 배포된 적이 없다. 필드별 구체적 지원 범위는 `get_capabilities`로 확인하며, 미구현 동작에서는 임의 `params`를 실행하지 않고 `unsupported`를 반환한다.

### 도구와 기본 action

| 도구 | 기본 action | 현재 구현 |
| --- | --- | --- |
| `get_capabilities` | `summary` | 릴레이 요약, `domain` (`params.domain`: `relay`/`android`), `function` (`params.name`) 조회. v0.8 앱 연결 시 스크립트 활성화 상태를 조회하며 구버전/오프라인은 `unknown`. |
| `query_scene` | `summary` | 기존 전체 장면 응답 기반 객체 수. `list`는 `params.offset`, `params.primitive`와 최상위 `limit` 지원. |
| `get_diagnostics` | `summary` | 릴레이 연결/대기 요청·한도와 연결 기기의 메모리, 장면 카운트, 최근 스크립트 시간·오류 상태. FPS와 격리 heap은 `unknown`. |
| `execute_scripts` | `run` | 개발용 Android에서 명시 활성화 시 JavaScript `params.code` 실행. 기기 1에서 v0.9.1 객체 조회·편집 및 메시 생성을 확인. |
| `query_scripts` | `list` | 선택 기기에서 저장된 코드의 ID/버전/실행 수 페이지를 조회하거나 `get`으로 원문 버전과 제한된 실행 이력을 조회한다. |
| `capture_viewport` | `capture` | v0.9 기기의 현재 SurfaceView JPEG. 기기 2에서 실기기 확인. |
| `render` | `start` | 미구현. |
| `import_asset` | `import` | 미구현. |
| `export_asset` | `export` | 미구현. |
| `manage_history` | `undo` | 미구현. 기본 action 지정이 원격 Undo 지원을 의미하지 않음. |
| `manage_job` | `get` | 릴레이 SQLite의 기기별 `execute_scripts` 결과·오류·상태 조회. 앱이 실행을 수락한 뒤에도 응답 유실/릴레이 재시작이면 적용 여부는 `unknown`. |

`get_capabilities.function`은 현재 해당 릴레이 도구의 이름·상태·기본 action만 반환한다. 향후 Android 기능별 조회는 명세 버전, 도메인/이름, 매개변수 및 필수 여부, 반환 구조, 예시, 제한·지원 여부를 필요한 만큼 페이지로 제공한다. v0.8에서는 연결된 기기의 스크립트 활성화 상태와 언어를 조회한다. 그 외 앱·API 버전과 상세 기능은 협상하지 않으므로 추정하지 않는다.

### 공통 결과와 오류

범용 도구 성공은 `status: "completed"`와 `result` 객체를 반환하고 필요한 경우 `warnings`를 포함한다. 실패는 `status: "error"`와 `error` 객체를 반환한다. `error`에는 `code`, 설명 `message`, 안전한 재시도 여부 `retryable`, 적용 여부 `outcome` (`not_applied` 또는 `unknown`)이 있다. 실행 추적 작업은 `operation_id`도 돌려준다. 시간 초과·연결 중단 후 결과를 확인할 수 없으면 `unknown`이고 자동 재전송하지 않는다. `unsupported`, `invalid_request`, `device_offline`, `too_many_requests`, `timeout_outcome_unknown`, `device_disconnected_outcome_unknown`, `device_error`, `invalid_device_response` 등을 사용한다.

스크립트 실행 오류의 선택적 `details`에는 `kind`, 최대 240자의 비밀 제거 `message`, `stage`, `script_index`, `object_index`, `vertex_index`, `index_index`, `line`, `column`, `stack_frames`가 포함될 수 있다. 누락/런타임 미제공 값은 null이다. 최대 40,000ms의 `execution_ms`, `validation_ms`, `apply_ms`도 가능한 경우만 전달한다. 원문 코드·스택 문자열·파일 경로·URL·토큰은 전달하지 않는다. 릴레이는 허용 필드와 값 범위를 다시 검사한다.

SDK의 `CallToolResult`를 이용해 같은 객체를 `structuredContent`와 JSON 텍스트 콘텐츠로 반환하고 오류에는 MCP `isError: true`를 설정하는 소스 구현이다. MCP SDK를 사용하는 로컬 통합 테스트와 Oracle localhost 호출에서 직렬화를 확인했다. ChatGPT 사용자 화면에서의 표시는 **미검증**이다. 기존 네 도구의 결과 형식은 그대로다.

### 장면 페이지와 리비전

현재 `summary`와 `list`는 Android에 기존 `get_scene`을 보내 **전체 장면**을 받아 릴레이에서 처리한다. 페이지를 나눠도 32 KiB 응답 제한을 해결하지 못하며, `next_offset`은 장면이 변경되면 중복·누락될 수 있다. `scene_revision`은 현재 `null`이며 일관성 보장은 없다. 향후 Android가 직접 필터·필드·페이지를 처리하고 리비전과 커서를 발급할 수 있을 때 지원 여부를 기능 명세에 알린다. 구버전 앱에는 기존 동작을 유지한다.

### 이미지 반환과 에셋

v0.9 `capture_viewport`는 현재 SurfaceView의 축소 JPEG를 MCP **image 콘텐츠**로 반환한다. 파일이나 큰 결과는 에셋 ID와 형식·크기·만료 정보로 참조하며, 문자열 경로나 에셋 ID 자체가 콘텐츠 전송이나 접근 권한을 보장하지 않는다. ChatGPT 이미지 표시는 기기 2에서 확인했다. 리소스 읽기와 파일 업로드·다운로드는 검증되지 않았다.

예약된 형태의 예시는 `{"status":"completed","result":{"asset":{"id":"불투명 ID","mime_type":"model/gltf-binary","size_bytes":1234,"expires_at":"만료 시각 또는 null"}}}`이다. 이 값은 접근 방법이나 권한을 제공하는 URL이 아니다. `capture_viewport`는 기기 2에서 실제 현재 뷰포트 JPEG를 MCP image 콘텐츠 블록으로 반환하고 ChatGPT가 인식한 것을 확인했다. 일반 에셋 저장·파일 업로드/다운로드는 아직 구현되지 않았다.

대용량 전송이 필요할 때는 `import_asset`/`export_asset`의 action 확장을 검토한다. 크기 제한과 청크 검증·무결성·인증·만료·정리 정책이 선행되어야 하며, 임의 서버 주소·파일 경로를 신뢰하지 않는다. 현재 캡처 전용 청크만 구현되었고 일반 에셋 저장·전송은 없다. WebSocket과 MCP 요청 한도는 각각 32 KiB, 기존 요청 기한은 40초다. Base64와 JSON은 전송량을 늘리므로 이미지 원본을 제한 크기만큼 넣을 수 없다.

### `execute_scripts` 추적 및 `manage_job.get`

`execute_scripts`는 선택적 최상위 `operation_id`를 받는다. 없으면 릴레이가 임의 ID를 생성하고 성공 또는 실행 후 실패 응답에 포함한다. `manage_job` 요청은 `{"request":{"action":"get","params":{"operation_id":"...","device_id":"<등록 기기 ID>"}}}`다. 현재 선택된 대상 기기와 지정 ID가 일치해야 하며 다른 기기의 기록은 조회할 수 없다.

상태는 `pending`, `completed`, `failed`, `unknown`이다. 레코드는 원문 코드/비밀이 아닌 payload SHA-256, operation/request ID와 제한된 결과 또는 오류만 담는다. SQLite에 기기당 최근 32건, 최대 7일 보관한다. 동일 ID + 동일 payload의 성공은 저장 결과를 반환하고 재실행하지 않는다. 다른 payload는 `operation_id_conflict`; pending은 `job_in_progress`; 알 수 없는 이전 상태는 `job_outcome_unknown`이다.

Android가 앱을 종료하거나 연결이 끊긴 뒤 적용 전/후 경계를 릴레이가 관찰하지 못할 수 있다. pending 레코드는 릴레이 재시작 시 unknown으로 전환한다. 기기가 성공 응답을 보냈어도 DB에 결과 저장이 실패하면 unknown을 반환한다. 이는 결과 조회 기능이지 장시간 앱 작업 프레임워크나 취소 API가 아니다. exactly-once 적용은 보장하지 않는다. `operation_id`를 명시하지 않은 실패 응답에는 생성 ID가 포함되므로 이후 `manage_job.get`에서 그 ID를 사용할 수 있다.

`get_diagnostics.summary`는 앱 PSS(KiB), Java heap used/committed/max(bytes), 격리 프로세스 heap 상태, 장면 object/mesh vertex/index count, 최근 실행·검증·적용 시간(ms)과 최근 실패 단계를 반환한다. FPS는 아직 샘플링하지 않아 unknown이다. 측정 시각과 status를 함께 표시하며 단발 요청으로 과도한 주기 계측을 하지 않는다.

## v0.11.3 메시 저장 및 GLB 한도

v0.12.8 로컬 후보: execute_scripts.run의 전체 코드 한도는 16,384 UTF-8 bytes이다. 8,192 bytes 초과 시 같은 기기에 script_capabilities를 질의하여 script_upload_version=1과 code_bytes=16384를 확인한 후 전송한다. 미지원 기기는 script_upload_unavailable로 거부한다. JSON params 전체는 최대 24,576 bytes, 청크는 최대 8,192 bytes씩 3개이다. 각 청크는 동일 요청 ID·deadline_ms·순번·Base64 data를 보내며 최종 execute_scripts params에 upload_size, chunks, sha256을 넣는다. Android는 순번, 용량, 기한, SHA-256, UTF-8을 검사한 뒤 기존 실행 경로에 연결한다. 연결당 동시 업로드 2개, 기한 만료·연결 종료 시 폐기, 오류 시 자동 재실행하지 않는다. 저장 코드 8 KiB, MCP 및 WebSocket 32 KiB, 실행 결과 64 KiB, 런타임 및 watchdog 한도는 그대로다. 입력 JSON 이스케이프 및 target_ids에 따라 실제 코드 수용량은 낮아질 수 있다. 로컬 모의 테스트 통과, 운영 배포 및 실기기 검증은 별도이다.

v0.12.7 릴레이는 query_scene summary/list를 앱의 query_scene 명령으로 전달한다. 앱이 최대 30,000 UTF-8 bytes WebSocket 응답에 맞게 페이지를 줄이며 next_offset을 반환한다. 변경 중 페이지의 일관성을 보장하는 scene_revision은 아직 null이다. 구버전 앱이 invalid_command를 반환하면 종전 get_scene 경로로 돌아간다. 2026-11-25 운영 릴레이에 반영하여 인증된 15개 도구 조회와 2개 기기 등록 보존을 확인했다. 연결 기기가 없어 실제 신·구 앱 조회 경로는 운영에서 확인하지 못했고, 두 경로는 로컬 모의 테스트를 통과했다.

`execute_scripts.run`의 params에는 code 또는 codes와 선택적 `target_ids` 배열(1~256개 고유 기존 ID)을 넣을 수 있다. 지정 객체와 그 조상만 스냅샷에 담으며 기존 객체 변경은 지정된 ID에만 허용하고 새 임시 핸들은 사용할 수 있다. 순환 검사와 변경 확정은 전체 장면을 기준으로 한다. 저장 모드 및 대상 미지정 실행은 종전 동작을 유지한다. 스냅샷 객체 또는 바이트 한도 초과는 `snapshot_too_large`와 stage/current/maximum/unit을 반환한다. v0.12.7 코드 전송은 8,192 bytes 제한이다. v0.12.8은 위 분할 전송 규격을 따른다.

v0.12.6 개발용 JavaScript `model.setParent(childId, parentIdOrNull)`은 월드 변환을 유지하며 부모를 변경하고 `model.setVisible(id, boolean)`은 객체 자신의 표시 플래그를 설정한다. 부모 숨김은 자손에게 전파되지만 자손 플래그는 보존된다. 생성된 `~0` 등 임시 핸들은 두 인수 모두에서 사용할 수 있다. 누락 객체, 순환, 역행렬 부재, 표현할 수 없는 shear 등은 전체 적용을 거부한다. `model.list/get`의 `parentId`는 문자열 또는 null, `visible`은 객체 자신의 Boolean 값이다.

단일 코드의 list/get은 실행 시작 스냅샷이며 예약된 변경은 보여주지 않는다. 다중 코드에서는 이전 코드의 parentId/visible을 가상 목록에 반영하지만 keep-world 계산으로 바뀌는 로컬 TRS는 실제 적용 단계에서 계산되므로 다음 코드의 list/get에 반영되지 않는다. Append/Replace는 새 임시 핸들만 변경하며 기존 부모는 읽기 참조할 수 있다. Update는 대상 child/id가 target_ids에 포함되어야 한다. 실행 변경 전체는 하나의 Undo로 적용되며 기존 제한 및 기본 OFF 정책을 유지한다. Android capability 응답에는 신규 함수 명세가 있으나 기존 Oracle 릴레이는 고정 목록을 사용하므로 MCP capability에는 표시되지 않는다. 새 API와 메타데이터 노출은 실기기 미검증이다.

v0.12.0 초기 단계는 객체별 선택적 `parentId`와 `visible` 필드를 JSON/packed metadata에 보존하고 복원 시 부모 참조·순환·깊이(최대 64)·중복 ID를 검증한다. v0.11.x 장면은 `parentId=null`, `visible=true`로 읽는다. 이 단계에서 MCP 모델링 API나 동적 capability는 추가되지 않았으며, 부모 변환 합성·reparent·상속 가시성·공간 질의가 동작한다고 표시하지 않는다. v0.11.2 실기기에서는 사용자가 `manage_job.get`을 확인했지만 capability에 미지원으로 나타나는 불일치를 관찰했다. 이 버전에서는 릴레이/플러그인 명세를 수정하거나 재배포하지 않았다.

내부 `TriangleMesh`는 불변 packed `DoubleArray` 정점/법선과 `IntArray` 인덱스로 보유하며 기존 Kotlin `List<Vec3>`/`List<Int>` constructor/property/`copy` 사용은 어댑터로 유지한다. 입력 List는 생성 시 복사한다. 장면 Undo/Redo 스냅샷은 불변 메시를 공유한다. Filament 일반 메시 index buffer는 UINT32이고 정점/인덱스 버퍼 크기는 `28 * vertexCount`와 `4 * indexCount`로 checked arithmetic을 적용한다. 퇴화 삼각형은 거부하거나 제거하지 않고, 생성 법선 기여를 0으로 두며 유효한 법선이 없는 정점은 +Y로 표시한다.

새 저장은 SHA-256 검증을 포함한 바이너리 메시 파일로 스트리밍하며, object/material/group/script 메타데이터와 packed geometry를 저장한다. 이전 JSON v1/v2는 계속 읽을 수 있고 다음 저장 시 바이너리 형식으로 전환한다. 저장은 AtomicFile로 교체한다. 읽기는 파일 길이와 packed 배열의 필요 크기를 먼저 비교하고, 현재 메모리 예산을 넘으면 원본을 변경하지 않고 실패한다. 기존 JSON v1/v2의 단일 메시 제한 65,536 정점/196,608 인덱스는 레거시 읽기 전용 제한이다.

로컬 SAF GLB 구조 한도는 파일 128 MiB, 1,024 primitive, **장면 누적** 1,000,000 정점/3,000,000 인덱스, node 2,048/depth 128이다. 이는 포맷 차원의 최대값이며 기기별 보장 한도가 아니다. 작업 전 파일 크기, 현재 Java heap 및 시스템 여유, 임시 변환/GPU staging 추정치와 Undo 이력에 보유된 고유 메시 바이트를 기준으로 추가 거부할 수 있다. 정점/인덱스 수·삼각형 배수·signed Int 범위·버퍼 경계·유한 수치·정수 곱셈 overflow를 검사한다. 큰 파일은 읽기/파싱 백그라운드 작업, 취소 및 진행률을 사용하며 전체 변경은 검증 완료 후 한 번에 적용한다. 렌더러/GPU 메모리는 Android에서 신뢰할 수 있는 가용량 API가 없으므로 현재 예산에서 직접 산정하지 않으며, Filament GPU 실사용 한계는 실기기에서 확인해야 한다.

원격 스크립트의 8 KiB 코드/16 MiB QuickJS/5초 watchdog/20,000 정점/60,000 인덱스, relay의 32 KiB WebSocket/40초 제한은 변경하지 않았다. 스크립트 장면 응답에 대형 정점 배열이나 바이너리 장면을 싣지 않는다. GLB UV/텍스처, external URI, extension, skin/animation/morph는 미지원이며 MCP `import_asset`은 unsupported다.

## 2026-11-25 v0.11.2 릴레이 배포

로컬 Android 테스트 66개와 릴레이 테스트 5개 통과 후 Oracle에 반영했다. 후보 `server.py`/`state.py` 해시를 검사하고, 원본 두 파일 및 SQLite DB를 `/home/opc/blender-mcp-relay/backup-v0112-20261125/`에 보관했다(디렉터리 0700, 파일 0600). 서비스 재시작 후 `blender-mcp-relay.service` active, 등록 기기 2개와 `jobs` 테이블 유지, 무인증 localhost `/mcp` 401을 확인했다. 서비스 메모리 한도 160 MiB, 관측 메모리 약 74 MiB였다. 인증된 사후 MCP discovery 및 실제 기기 `manage_job.get` 호출은 미검증이다. Caddy, 터널 설정, 다른 서비스는 변경하지 않았다.

## 2026-11-24 릴레이 배포 검증

로컬 임시 DB·모의 WebSocket·MCP 클라이언트 통합 테스트에서 기존 4개와 신규 11개 도구, 요청 스키마, 기본 action, 성공/오류 콘텐츠와 `isError`, 페어링 및 인증을 검증했다. Oracle `blender-mcp-relay.service`는 127.0.0.1:18777에서 갱신했으며 인증된 localhost에서 15개 도구와 `get_capabilities`/미지원 응답을 확인했다. 원본 `server.py` 백업은 `/home/opc/blender-mcp-relay/server.py.pre-generic-20261124`이다. 무인증 MCP, 공개 MCP 경로와 무인증 WebSocket 차단, 잘못된 페어링 코드 거절 및 Chess Mine HTTP 응답을 확인했다.

사용자는 ChatGPT에서 새 도구 목록과 임시 이미지의 시각 인식을 확인했고, 임시 이미지 action은 이후 제거했다. 기기 2에서 v0.8 스크립트로 토러스를 생성했으며 대용량 파일 전송은 미검증이다.


## v0.8 개발용 execute_scripts

요청은 `{"request":{"action":"run","params":{"code":"..."}}}`다. 코드 UTF-8 1~8192바이트, 결과 IPC 최대 65536바이트, 신규 메시 0~16개·총 20000정점·60000인덱스로 제한한다. JavaScript `model.mesh(name, vertices, indices)`와 아래 v0.9.1 객체 API를 노출하며, 각 vertex는 유한한 `[x,y,z]`, indices는 범위 내 정수의 삼각형 목록이다. 구체적인 토러스 요청은 `examples/torus-execute-request.json` 참조.

Android 설정에서 명시적으로 개발용 옵션을 켠 경우에만 사용 가능하다. 신규 설치 기본 OFF이고 선택한 설정을 유지한다. 일반 스크립트 오류·정상 취소는 설정을 유지하며, 격리 프로세스 비정상 종료·타임아웃·안전 불명 오류에서는 옵션을 끈다. Android `isolatedProcess` 서비스는 권한 없이 실행되도록 선언하고 QuickJS 16 MiB 메모리·256 KiB 스택, 독립 5초 watchdog 및 부모 8초 기한을 설정한다. 프로세스 종료·재시작과 권한 경계는 실제 기기에서 검증하지 않았다.

결과는 백그라운드에서 재검증하고 기존 장면 객체가 바뀌지 않았을 때만 메인 스레드에서 전체 적용하며 Undo 한 단계다. v0.8 성공 응답은 `created_ids`와 `created_count`를, v0.9.1은 여기에 `output` JSON 값을 추가한다. v0.9.1 조회·수정·삭제만 수행한 경우 생성 수는 0이며 `output`을 지정하지 않으면 null이다. 릴레이는 필드, 고유 ID·개수 및 직렬화된 출력의 8192바이트 한도를 검증한다. 잘못된 응답은 이미 실행됐을 가능성이 있으므로 결과를 unknown으로 보고 재전송하지 않는다. 실패는 오류 코드이며 응답 유실·시간 초과 시 적용 여부가 불확실할 수 있어 자동 재전송하지 않는다. 원격 취소 도구는 없으며 앱 연결 종료나 설정 해제 시 진행 중인 실행을 취소한다.

`get_capabilities.summary`의 `android.execute_scripts`는 연결된 앱이 응답하면 `development_enabled` 또는 `development_disabled`, 구버전·오프라인이면 `unknown`이다. 기존 4개 도구, 인증 및 15개 도구의 입력 스키마는 유지한다. 32 KiB 메시지/40초 릴레이 제한은 그대로다. 대용량 전송은 미구현이며 코드 보관·Append는 v0.10.1에서 지원한다. 현재 뷰포트 캡처는 v0.9 기기 2에서 실제 이미지 반환을 확인했다.

2026-11-25: 릴레이 v0.8 로컬 테스트와 후보 파일 검증 뒤 Oracle에 배포했다. 배포 전 파일은 `/home/opc/blender-mcp-relay/server.py.pre-v08`에 보관했다. 기기 2에서 원격 토러스 생성은 확인했으며 격리·강제 종료 경계는 실기기 미검증이다.

## 복수 기기 등록과 대상 선택

기존 토큰 해시를 유지하는 트랜잭션 마이그레이션을 수행하며, 이전 DB는 자동 백업한다. 각 기기는 고유한 32자리 ID, 선택적 이름과 별도 토큰을 가진다. 현재 기기 응답은 토큰만 반환하므로 기존 Android v0.8 APK의 변경은 필요하지 않다. 각 기기당 WebSocket 하나를 허용한다. 동일 토큰의 중복 연결은 거절한다.

`get_capabilities`의 기존 `request` 스키마를 이용해 `{"request":{"action":"list_devices","params":{}}}`로 등록 ID·이름·연결 상태를 확인하고, `{"request":{"action":"select_device","params":{"device_id":"기기ID"}}}`로 연결된 기기를 선택한다. 등록이 정확히 한 대이고 명시 선택이 없으면 그 기기를 사용한다. 등록이 둘 이상이고 선택이 없다면 한 대만 연결되어 있어도 `device_selection_required`다. 선택 기기가 오프라인이면 `device_offline`, 폐기되었다면 `selected_device_revoked`이며 다른 기기로 자동 전환하지 않는다.

선택은 MCP 세션별이 아니라 **릴레이 프로세스 전체에 공유**되고 릴레이 재시작 시 초기화된다. 선택 변경은 이미 시작한 요청의 대상을 바꾸지 않지만, 여러 호출자가 선택과 편집을 동시에 하면 다른 호출자가 그 사이에 선택을 바꿀 수 있으므로 호출을 직렬화해야 한다. 요청 시작 시 기기 ID와 WebSocket을 고정하며, 다른 기기가 보낸 같은 ID의 응답은 무시하고 연결 종료 시 그 기기의 대기 요청만 실패시킨다. 레거시 네 도구도 같은 대상으로 라우팅한다. 기존 MCP 스키마와 기기 페어링·WebSocket 입력은 바꾸지 않았다.

운영 DB와 이전 소스 백업: `/home/opc/blender-mcp-relay/backup-multidevice-retry/` (0700, DB 및 파일 0600). 복원 시 신규 등록·발급 이후 DB를 무조건 덮어쓰면 유실되므로 변경 여부를 먼저 확인해야 한다. 테스트는 임시 DB와 모의 기기로 수행했으며 두 실제 기기 연결은 미검증이다.

## v0.9 현재 뷰포트 캡처

`capture_viewport` 요청은 `{"request":{"action":"capture","params":{}}}`이며 기존 입력 스키마는 바뀌지 않는다. 선택한 연결 기기의 최근 SurfaceView 프레임을 PixelCopy로 최대 긴 변 640픽셀 JPEG 품질 70, 최대 262144바이트로 복사한다. 카메라·장면·선택을 변경하지 않으며 선택 재질은 포함, 별도 Android 기즈모 오버레이와 UI는 제외한다. 캡처 실패·비활성 표면·오프라인·구버전 앱은 오류로 반환한다. 구버전이 `invalid_command`를 반환하면 릴레이는 `unsupported`로 변환한다.

Android는 `capture_viewport` 명령을 받고 `{"id":"...","kind":"capture_chunk","seq":0,"data":"<base64>"}`를 순서대로 보낸 뒤 `{"id":"...","ok":true,"result":{"mime":"image/jpeg","chunks":1,"size":123,"sha256":"..."}}`를 보낸다. 청크는 원본 최대 12288바이트, 최대 22개, 전체 262144바이트다. 릴레이는 대상 기기와 WebSocket·요청 ID를 고정하고 순서/중복·크기·SHA-256·JPEG 헤더와 치수(최대 640)·시작/종료 마커를 검사한다. 전체 JPEG 디코딩 검사는 수행하지 않는다. 연결 종료, 잘못된 조각 또는 15초 경과 시 메모리를 해제하고 오류를 반환하며 재전송하지 않는다. 릴레이에서 최대 두 건, 기기당 한 건을 허용한다. 기존 WebSocket 32 KiB 제한은 유지한다.

`get_capabilities.summary`의 `android.capture_viewport.status`는 v0.9 앱이 지원을 알리면 `supported`, 구버전·오프라인·미선택이면 `unknown`이다. `supported`는 표면에 이미 프레임이 준비됐다는 보장은 아니다. 기기 2에서 640×413 JPEG가 ChatGPT에 반환되고 이미지 인식이 가능함을 확인했다. 기존 토큰·기기 등록 DB를 보존했으며 Oracle 롤백용 소스와 DB 백업은 `/home/opc/blender-mcp-relay/backup-v09-capture/`에 있다.

## v0.9.1 스크립트 객체 API

스냅샷은 실행 시작 시 최대 256개 객체, 64 KiB이며 각 객체는 id, name, primitive, position, rotation, scale과 PBR material을 포함한다. 기본 재질은 스냅샷 용량을 아끼기 위해 생략할 수 있으나 실행기에서 기본값을 채워 `model.list()`/`model.get(id)`에는 항상 반환한다. 이들은 복사본이다. `model.output(value)`는 최대 8 KiB JSON 결과를 전달한다. `model.setTransform(id, {position?, rotation?, scale?})`, `model.setMaterial(id, material)`, `model.rename(id, name)`, `model.delete(id)`는 변경을 예약한다. 변환은 유한한 세 숫자의 배열이며 스케일은 양수다. `model.mesh(name, vertices, indices)`는 `~0` 등 임시 핸들을 돌려주며 같은 실행의 편집 명령에 쓸 수 있다. 성공 응답의 `created_ids`는 생성 순서의 실제 ID다. 조회 스냅샷은 예약된 변경을 반영하지 않는다.

## v0.11.0 PBR material

객체 material JSON은 `{"baseColor":[r,g,b,a],"metallic":0,"roughness":0.7,"emissive":[r,g,b]}`다. baseColor 채널·alpha와 metallic·roughness는 유한한 0..1, emissive 채널은 유한한 0..100이다. 모든 필드는 필수이며 모르는 필드는 거부한다. alpha<1이면 투명 PBR 재질로 렌더링하고 alpha=1은 불투명 경로다. 텍스처, alpha mask, double-sided 설정은 아직 없다.

```js
model.setMaterial(objectId, {
  baseColor: [0.08, 0.35, 0.8, 1],
  metallic: 0.7,
  roughness: 0.25,
  emissive: [0, 0, 0]
});
model.output(model.get(objectId).material);
```

`get_scene`, `model.list/get`에서 material을 조회하고 앱 UI에서 선택 객체 1개 또는 복수 선택에 같은 값 적용, 저장/복원, Undo/Redo를 지원한다. `execute_scripts`의 한 작업으로 검증 후 원자적으로 반영한다. `run_saved mode=update`는 `target_ids`에 명시된 기존 객체만 수정할 수 있고 material 변경도 동일한 제한을 따른다. Append/Replace는 해당 실행에서 만들어진 임시 핸들만 material 변경할 수 있다. 스크립트 실행 기능은 계속 개발용이며 기본 OFF다. 기존 장면은 객체 material이 없으면 기본값으로 읽는다. 이전 앱은 신규 material 값을 무시할 수 있으며 해당 앱에서 다시 저장하면 사용자 지정 material이 사라질 수 있다.

v0.11.0에서 GLB import와 `import_asset` MCP 구현은 제공하지 않는다. 기존 장면 모델에 glTF node hierarchy, UV/texture, 다중 primitive 자산이 없으므로 이 정보 없이 파일을 가져왔다고 표시하지 않는다. SAF 로컬 GLB 가져오기는 v0.11.1 후속 범위다. 자동 URL 다운로드, 애니메이션, skin, morph/modifier는 미지원이다.

Oracle 릴레이 v0.11 기능 명세 변경은 로컬 테스트와 분리 후보 검증 후 배포했다. 이전 소스와 SQLite 백업은 서버 `/home/opc/blender-mcp-relay/backup-v011/`에 보관한다. 릴레이 재시작으로 기기 선택은 초기화된다. 배포 후 플러그인 진단 연결을 확인했으며, v0.11 기기의 실제 재질 명세 조회는 기기 재연결 후 확인해야 한다.

최대 변경 64건, 새 메시 16개, 정점 20000개, 인덱스 60000개. 결과 전체 검증과 원본 장면 동일성 검사 후 한 번에 적용하며 실패 시 부분 적용하지 않는다. 오래된 장면, 존재하지 않는 ID, 중복 삭제, 잘못된 변환 및 한도 초과는 거부한다. 장면 변경 없이 조회만 할 수 있다. 기즈모·그룹 등의 기존 상태와 API는 유지한다. 객체 조회·편집·생성·삭제는 기기 1에서 확인했으며 독립 프로세스 권한·강제 종료와 실패 원자성은 실기기 미검증이다.

2026-11-25: 기기 1의 v0.9.1 조회 스크립트가 릴레이의 구버전 결과 검증 때문에 `invalid_device_response`로 거절된 사실을 확인했다. 릴레이 검증을 수정하고 구버전·조회 전용·혼합·잘못된 응답의 로컬 회귀 테스트를 추가했다. 수정 후 기기 1에서 조회·생성·편집·삭제를 확인했다.

수정 릴레이는 로컬 테스트와 분리된 Oracle 후보 검증을 거쳐 배포했다. 기존 소스 및 DB 백업은 Oracle `/home/opc/blender-mcp-relay/backup-v091-result-fix/`에 있다. 릴레이 재시작으로 전역 기기 선택은 초기화되므로 여러 등록 기기 중 대상을 다시 선택해야 한다.

## v0.10.0 순차 스크립트

`execute_scripts` 요청은 `{"request":{"action":"run","params":{"codes":["...","..."]}}}`이며 기존 `params.code`도 유지한다. 1~4개 코드, 합계 8192 UTF-8 바이트까지 한 격리 런타임에서 순차 실행하며 16 MiB와 5초 watchdog, 변경·메시·정점·인덱스 제한을 전체 요청이 공유한다. 각 코드는 별도 함수로 실행되고 다음 코드의 list/get은 이전 변경이 반영된 가상 장면을 본다. 생성 객체의 `~0` 등 임시 핸들을 다음 코드에서도 쓸 수 있다. 코드는 하나라도 실패하면 적용하지 않고, 성공 후에도 장면 충돌·검증 실패 시 전부 거부한다.

각 코드가 새로 만든 객체에 코드별 고유 그룹을 부여하며 기존 객체의 수동 그룹은 변경하지 않는다. 성공 응답은 기존 created_ids/created_count와 `output` 배열을 담는다. 배열 원소는 `index`, 해당 코드의 영구 `created_ids`, `output`이다. 코드별 output의 합은 직렬화 기준 최대 6144바이트이며 릴레이의 최종 output 한도는 8192바이트다. 생성 후 같은 일괄 실행에서 삭제된 객체의 ID도 생성 이력에 포함될 수 있다. `get_capabilities`의 `android.execute_scripts.batch_scripts`는 지원이면 supported, 구버전·불명은 unknown이다. 구버전 기기에 codes 요청은 unsupported다. v0.10.0 당시 코드 저장·이력·Append/Replace/Update는 미지원이었다. 순차 실행과 그룹은 기기 1에서 확인했다.

Oracle 릴레이는 v0.10.0 후보 검증 후 배포했다. 배포 전 소스와 DB 백업은 `/home/opc/blender-mcp-relay/backup-v010/`에 있다. 재시작으로 전역 기기 선택은 초기화되며 두 등록 기기는 유지된다.

## v0.10.1 저장된 스크립트

`execute_scripts.save_run`의 params는 `{"codes":["..."]}`다. 성공한 각 코드의 script_ids가 기존 created_ids/created_count/output과 함께 반환된다. `query_scripts.list`의 params는 선택적 `offset`(최대 10개 반환), `query_scripts.get`은 `{"script_id":"..."}`다. `execute_scripts.update_source`는 `{"script_id":"...","expected_version":1,"code":"..."}`이며 자동 실행 없이 버전을 추가한다. `execute_scripts.run_saved`는 `{"script_id":"...","mode":"append"}`이며 최신 버전을 명시 실행한다. Append의 변경·삭제 대상은 해당 실행에서 생성한 임시 핸들로 한정된다. v0.10.2에서 Replace는 unsupported였으며 v0.10.3의 명시적 Replace는 아래와 같다.

ID·원문 버전과 성공 실행별 생성 객체 ID는 장면 파일에 포함되며 32개 코드, 코드당 4개 버전·16개 성공 실행, 각 코드 8192바이트 제한이다. 질의 결과는 24576바이트 이하이며 초과 시 오류다. 기록은 그룹과 독립적이며 기존 객체 삭제·그룹 변경에 따라 갱신하지 않는다. 이력 삭제 기능은 아직 없어 한도에 도달하면 추가 보관을 거부한다. 출력·실패·시간 기록은 없다. 코드와 장면 변경은 Undo 한 단계이며 일반 장면 저장으로 지속된다. 코드 로드 시 자동 실행하지 않고 예전 파일의 누락 이력은 빈 목록으로 읽는다. v0.10.1 실기기 검증은 남았다.

Oracle 릴레이는 분리 후보 검증 후 v0.10.1을 배포했다. 기존 소스와 DB 백업은 `/home/opc/blender-mcp-relay/backup-v0101/`에 있다. 릴레이 재시작으로 전역 기기 선택은 초기화된다.

## v0.10.2 제한적 Update

`execute_scripts.run_saved` params는 `{"script_id":"...","mode":"update","target_ids":["..."]}`다. 대상은 현재 존재하는 고유 ID 1~16개이며 저장된 코드가 대상을 벗어나거나 객체 생성·삭제를 요청하면 전체를 거부한다. 대상 객체의 이름·위치·회전·크기만 변경하고 ID·그룹은 보존한다. 실행 중 장면이 변경되면 거부하며 장면과 성공 이력은 하나의 Undo로 기록한다. 이력에는 mode=update와 target_ids가 추가되며 과거 이력의 mode 누락은 append다.

v0.10.2에서 Replace는 기준 상태 및 의존성 정보가 없어 unsupported였다. v0.10.3에서는 아래의 명시적 삭제·재생성 정책을 사용한다. `get_capabilities`는 v0.10.2에서만 update 지원을 광고한다. 개발용 스위치는 기본 OFF로 설치되고 사용자가 선택한 값을 유지한다. 일반 JS 오류·검증/충돌 거부·정상 취소는 유지하되 비정상 종료·watchdog 타임아웃·안전 불명 오류는 OFF로 저장한다. 실행 중 앱 프로세스가 비정상 종료돼 결과가 불명확하면 다음 시작에서 OFF로 전환한다. 저장 코드는 자동 실행하지 않는다. 기기 1에서 v0.10.2 Update와 이력 복원을 확인했으며 강제 종료·권한 경계는 미검증이다.

Oracle 릴레이는 v0.10.2 분리 후보를 검증한 뒤 배포했다. 이전 소스와 DB 백업은 `/home/opc/blender-mcp-relay/backup-v0102/`에 있다. 릴레이 재시작 시 공유된 기기 선택은 초기화된다.

## v0.10.3 Replace와 이력 삭제

`execute_scripts.run_saved`의 params `{"script_id":"...","mode":"replace"}`는 해당 코드의 모든 생성 이력에서 현재 존재하는 객체를 대상으로 한다. 이미 삭제된 ID는 건너뛰고 대상이 없거나 다른 코드의 생성/Update 이력과 중복되면 `replace_conflict`로 거부한다. 그룹 이동·이름·변환의 수동 수정 여부와 무관하게 명시적 Replace는 해당 객체를 삭제한다. 다른 그룹 동료 객체는 건드리지 않으며 일반적인 코드 참조·의존성은 분석하지 않는다. 대상이 삭제된 가상 장면에서 최신 코드를 실행하고 새 객체가 최소 하나 남는 경우에만 장면과 이력을 함께 확정한다. 기존 ID는 사라지며 성공 시 `replaced_ids`와 `created_ids`를 반환한다. 실패나 실행 중 충돌은 기존 장면에 적용하지 않는다. 성공은 하나의 Undo다.

`execute_scripts.delete_script` params `{"script_id":"...","expected_version":1}`은 코드와 이력만 지우고 장면 객체는 삭제하지 않는다. 버전 불일치는 거부하며 Undo와 장면 저장을 지원한다. 일반 의존성 파악과 자동 병합은 미구현이다. 구버전 기기는 지원하지 않는다. 새 기능은 실기기 검증 전이다.

Oracle 릴레이는 후보 검증 후 v0.10.3을 배포했다. 배포 전 소스와 DB는 `/home/opc/blender-mcp-relay/backup-v0103/`에 보관하며, 응답 검증 보강 직전 백업은 `backup-v0103b/`에 있다. 재시작으로 공유 기기 선택은 초기화된다.

## v0.12.9 메시 원점 (로컬 후보)

`model.mesh(name, vertices, indices, {origin:"center"})`는 입력 정점의 축 정렬 경계 상자 중심을 객체 위치로 사용하고 정점에서 중심을 뺍니다. `{origin:"keep"}` 또는 네 번째 인자 생략은 기존 동작입니다. 새 원점은 생성 단계에서 원자적으로 적용되며 배치의 이후 코드에서 조회할 수 있습니다. 후속 setTransform은 원점 기준의 일반 변환입니다. 기존 메시 원점은 자동 변경하지 않습니다. 새 옵션은 mesh_origin_center 지원 기기에서만 사용합니다.

## v0.13.0 격리 실행 결과 IPC (로컬 후보)

결과 JSON의 UTF-8 상한은 8,388,608 bytes이다. Android 내부 Messenger BEGIN(2)에 size/chunks/sha256(byte[32])와 ACK Messenger를 포함하고 CHUNK(3)의 arg1은 0부터 시작하는 순번, bytes는 65,536바이트(마지막만 짧음)이다. 최대 128개, 각 청크가 복사된 뒤 ACK(4)의 arg1으로 확인한다. 모든 청크 확인 뒤 기존 what=1 완료 메시지를 보내고 호스트는 길이/해시/엄격한 UTF-8/형상과 장면 검증을 거쳐 한 번에 적용한다. 전송은 총 12초 및 청크 ACK 2초, 실행 watchdog 5초, 호스트 타임아웃 27초이다. 실패 시 부분 적용하지 않는다. 네트워크 프로토콜과 모델링 개수·메모리 제한, model.output 크기 제한은 그대로다. capability result_bytes/result_chunk_bytes는 기기 지원에 따라 반환한다. 상한 초과는 invalid_result 및 stage=result/current/maximum/unit=bytes로 반환한다. 실제 8 MiB 메시 생성 및 Binder 기기 테스트는 아직 미검증이다.

## v0.13.1 IPC 한도 갱신 (로컬 후보)

위 v0.13.0 규격에서 결과 상한은 16,777,216 bytes, 청크는 131,072 bytes로 변경한다. 최대 청크 128개, ACK 흐름 제어, 시간 제한, 입력 코드/스냅샷/QuickJS 메모리/정점/인덱스 제한은 동일하다. capability result_bytes=16777216, result_chunk_bytes=131072. 16 MiB는 전송 상한이며 실제 스크립트 생성 가능량은 다른 자원 제한에 따른다.

### 지원 기기에서 단일 정점 편집 (v0.14)

`get_capabilities`의 `android.execute_scripts.vertex_edit`에서 지원 여부를 확인합니다. 정점 인덱스는 0부터 시작합니다. 좌표는 메시 원점 기준 로컬 절대 좌표입니다.

- 조회 `query_scene`에 `{"action":"vertex","params":{"object_id":"OBJECT_ID","vertex_index":0}}`을 보냅니다.
- 이동 `execute_scripts`에 `{"action":"move_vertex","params":{"object_id":"OBJECT_ID","vertex_index":0,"position":[0,1,0]}}`을 보냅니다. 기기의 원격 스크립트 활성화가 필요합니다.
- 두 응답은 `object_id`, `vertex_index`, `position`, `vertex_count`를 반환합니다. 저장된 사용자 메시를 대상으로 하며, 이동은 객체 ID와 삼각형 인덱스를 유지합니다. 공유 메시를 쓰는 다른 객체는 기존 형상을 유지합니다.

### MCP 메시 편집과 장면 조명·카메라 (v0.17)

`get_capabilities`의 `android.execute_scripts.scene_details`에서 지원 여부를 확인합니다. 편집에는 Android 앱에서 원격 스크립트 활성화가 필요합니다. 아래 인자는 각 도구의 `request.params`에 넣습니다.

| 도구와 action | 인자 |
| --- | --- |
| `query_scene`의 `mesh_detail` | `object_id`. 페이지를 지정하려면 `offset`과 `limit`(1~24)을 함께 전달합니다. 삼각형 인덱스, 세 정점의 인덱스와 로컬 좌표, UV, 적용 재질을 반환합니다. |
| `execute_scripts`의 `mesh_edit` | 아래 표의 `action`, `object_id`, 추가 인자 |
| `query_scene`의 `studio` | 빈 객체. 현재 조명과 저장된 카메라를 반환합니다. |
| `execute_scripts`의 `studio_edit` | `action: "lighting"`과 `lighting: {direction:[x,y,z],color:[r,g,b],intensity,ambient,background:[r,g,b]}` 또는 `action: "camera"`와 `camera: {eye:[x,y,z],target:[x,y,z],fov_degrees}`. 카메라에 `null`을 보내면 저장 구도를 지웁니다. |
| `capture_viewport`의 `capture` | `view: "saved"`, 선택적으로 `max_dimension`. 저장된 카메라로 촬영합니다. |

| `mesh_edit`의 내부 action | 추가 인자 |
| --- | --- |
| `move_face` | `face_index`, `delta:[x,y,z]` |
| `move_edge` | `face_index`, `edge`(0~2), `delta:[x,y,z]`. 모서리 슬롯은 면의 각 인덱스에서 다음 인덱스로 이어집니다. |
| `extrude_face` | `face_index`, `distance`. 삼각형을 로컬 법선 방향으로 밀고 옆면을 추가합니다. 원래 면 인덱스는 돌출된 끝면을 가리킵니다. |
| `face_material` | `face_index`, `material:{baseColor:[r,g,b,a],metallic,roughness,emissive:[r,g,b]}`. `null`이면 객체 기본 재질로 돌아갑니다. |
| `uv` | `coordinates:{"0":[u,v],"1":[u,v]}`. 키는 정점 인덱스입니다. 값 `null`은 해당 UV를 지웁니다. 요청당 최대 256개입니다. |
| `texture` | `texture:{width,height,rgba_base64}`. 텍스처는 최대 64×64의 행 우선 RGBA8 원시 바이트입니다. RGB를 재질 색상에 곱하고 투명도는 재질에서 가져옵니다. 미지정 UV는 `[0,0]`입니다. `texture:null`은 텍스처를 지웁니다. |

면과 정점 인덱스는 0부터 시작합니다. 좌표와 이동량은 메시 로컬 기준입니다. 연결된 삼각형은 공유 정점의 이동을 따라가며, 같은 메시를 참조하는 다른 객체의 형상은 보존됩니다. 각 편집 요청은 Undo 한 단계입니다.

```json
{"request":{"action":"mesh_edit","params":{"action":"move_face","object_id":"OBJECT_ID","face_index":0,"delta":[0,0.25,0]}}}
```

## 실험 제어

v0.20.1은 화면이 필요하다. v0.20.2부터 timeline_version 2를 알리며, 중계 서버의 timeline.foreground_only가 false이면 원격 세션이 살아 있는 동안 화면을 닫아도 사용할 수 있다. 조회는 query_scene의 timeline, 변경은 execute_scripts의 timeline_edit을 사용한다. 변경은 개발용 원격 스크립트 허용이 필요하다. 앱 기능 조회에서 timeline 지원을 먼저 확인한다.

- 조회 예시 `{"action":"timeline","params":{"object_id":"대상ID"}}`. 객체를 생략하면 공통 시간과 조건만 반환한다. key_ms는 처음 64개만 제공한다. 물체 값은 부모 기준 지역 좌표이며 position은 현재 시간의 키프레임 표본이다. original_position은 편집 원본이다.
- 변경 예시 `{"action":"timeline_edit","params":{"op":"seek","ms":1250}}`. ms는 0 이상의 정수 밀리초다.
- play, pause, save, reset은 추가 인수가 없다. save는 세션 내 시점 저장이다. reset은 저장 시점과 캐시를 비우고 원본으로 돌아간다. restore와 seek는 ms를 받는다.
- configure는 hz(60, 120, 240, 480), gravity_y, object_id와 mass_kg 쌍 중 필요한 값을 받는다.
- key와 delete_key는 object_id와 ms를 받는다. key는 position, rotation(도), scale의 세 성분 배열을 선택적으로 받는다. 같은 시점의 키는 갱신한다.
- 저장 시점은 최대 32개이며 장면이 바뀌면 사라진다. 실험 조건 복원 시 중력 및 계산 주기 기본값도 복원한다. 각도 변화율은 오일러 각 성분별 라디안/초다. 0.20에서는 키프레임만 계산한다.

- 저장 시점, 재생 위치와 질량은 세션 메모리에 있다. 운영체제가 프로세스를 종료하거나 세션이 종료되면 이 정보는 사라질 수 있다. 원격 키 변경은 장면 복구본에도 반영한다.
- 화면 캡처와 별도 시점 관찰은 모두 활성 렌더러가 필요하다. capture_viewport.foreground_only는 true다. viewport_attached는 화면 연결 여부이며 구버전은 null이다. 화면이 분리된 경우 viewport_unavailable을 반환한다.

## 0.21 병진 운동

- 기능 조회에서 timeline.operations에 physics가 있을 때 사용한다. timeline_version은 3이다. 변경은 기존 원격 스크립트 권한을 따른다.
- 실행 예시 `{"action":"timeline_edit","params":{"op":"physics","object_id":"대상ID","enabled":true,"force_n":[2,0,0],"velocity_m_s":[0,3,0]}}`. 질량과 중력은 configure로 지정한다. 외력과 속도는 생략할 수 있고 새로 시작하면 기본값은 영벡터다.
- 부모와 키프레임이 없는 물체만 지원한다. 현재 시점에서 운동을 시작한다. 외력만 바꾸면 기존 위치와 속도가 이어진다. 과거로 이동해 조건을 바꾸면 대상의 이후 구간을 대체한다. enabled가 false이면 해당 물체의 운동 기록을 제거한다. 원본의 위치 변경, 부모 지정, 키 추가 시에도 해당 궤적이 해제된다.
- 단위는 m, kg, s, N이며 Y축이 위쪽이다. 질량은 1e-9 kg 이상, 중력과 입력 외력 및 속도는 성분별 절댓값 1e6 이하다. 중력은 Y축 성분이며 기본값은 -9.81 m/s²이다.
- timeline 조회 시 dynamic_count와 객체별 physics_enabled, physics_active, object_motion, force_n, acceleration_m_s2를 확인한다. 물리 구간 밖에서는 가속도 값이 null이다. 원본 장면 조회와 타임라인 미리보기는 별개다.
- 운동 조건은 세션 메모리에 보관한다. reset은 원본 시점으로 복귀하고 저장 지점과 계산 캐시를 지운다. 운동 설정은 재생을 위해 유지한다. 충돌과 회전 동역학은 지원하지 않는다.
