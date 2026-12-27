# Blender MCP Android 편집기

Blender 엔진을 이식한 앱이 아니라 Android 기기에서 Filament 1.56.0으로 렌더링하는 독립 3D 편집기입니다. 사용자 직접 편집과 MCP(Model Context Protocol) 기반 AI 모델링을 같은 장면에서 제공합니다.

현재 개발 버전은 **v0.21.0-dev (버전 코드 63)** 입니다. 운영 중계 서버는 v0.21.0입니다. 새 앱의 실기기 검증은 남아 있습니다. 변경 이력은 [CHANGELOG.md](CHANGELOG.md), 이후 개발 방향은 [PLAN.md](PLAN.md), 상세 규약은 [PROTOCOL.md](PROTOCOL.md)를 참고하세요.

## 사용 방법

- 물체를 선택하고 물리 패널에서 ‘현재 시점부터 물리 적용’을 누릅니다. 질량, 외력, 속도를 설정한 뒤 재생합니다. 부모와 키프레임이 모두 없는 물체에 적용할 수 있습니다. 바닥 충돌은 아직 계산하지 않습니다.

- 뷰포트에서 객체를 짧게 탭하면 선택되고 주황색으로 표시됩니다. 빈 공간을 탭하면 선택이 해제됩니다. 목록에서 선택해도 같은 상태로 동기화됩니다. 큐브·구와 일반 삼각형 메시를 탭해 선택할 수 있습니다.
- 한 손가락으로 드래그해 카메라를 회전하고 두 손가락으로 이동하거나 핀치로 확대·축소합니다.
- 선택 객체에는 축별 색상과 X·Y·Z 글자가 있는 이동 화살표, 그리고 회색 X·Y·Z 회전 링이 함께 표시됩니다. 화살표를 잡아 이동하고 링을 잡아 해당 월드축으로 회전합니다. 이동 화살표는 이전보다 약 18% 짧습니다. 드래그가 시작되면 동작과 축이 고정되고, 링 밖으로 손가락이 나가도 회전 추적을 계속합니다. 겹치면 터치 지점에서 가까운 쪽을 선택합니다. 한 번의 드래그는 한 번의 실행 취소 항목입니다. 크기 모드에서는 축별 색상·글자가 있는 크기 핸들을 표시합니다. 회전 링은 이전보다 20% 크게 표시됩니다.
- 상단 **설정**에서 기즈모 자석을 켜고 양의 십진수 감지 거리를 지정할 수 있습니다. 기본은 OFF / 0.1이며 OFF에서도 거리는 저장됩니다. 이동 중 다른 객체의 경계·중심 정렬점이 감지 범위에 들어오면 붙고 대상 이름·정렬 유형과 가이드가 표시되며, 감지 거리의 1.5배를 벗어나면 자유 이동으로 풀립니다. 대상이 없으면 이동을 양자화하지 않습니다.
- 객체 패널의 **이름** 버튼으로 1~60자의 이름을 지정할 수 있습니다. 옛 장면은 기본 이름을 자동으로 받습니다.
- 객체 패널의 위치 조정 버튼은 선택 객체를 X·Y·Z축으로 0.1씩 움직입니다. 변환 대화상자에서 위치·회전(도)·크기를 숫자로 정확히 입력할 수 있습니다. 변경은 실행 취소·다시 실행할 수 있습니다. ±0.1 버튼은 십진수로 증분을 계산하며 숫자 입력과 MCP 값은 스냅하지 않습니다.
- 상단에서 저장·불러오기를 사용합니다. 장면 제목의 점은 저장되지 않은 변경을 뜻합니다. 저장본과 별도로 임시 복구본을 유지하며, 다음 실행에서 복구 여부를 선택할 수 있습니다. 불러오기·뒤로 종료 시 저장되지 않은 변경을 확인합니다. 새 저장은 packed binary 메시 파일과 JSON metadata를 사용하고 기존 JSON v1/v2 장면·스크립트는 읽어 마이그레이션합니다. 저장/복원 및 GLB 파싱은 작업 스레드에서 처리하지만 종료 직전 복구 저장은 동기식일 수 있습니다. 화면 회전 시 장면·선택·편집 이력을 유지합니다.
- 도구 모음의 **GLB 가져오기**에서 로컬 `.glb` 파일을 선택합니다. 가져오기는 백그라운드에서 검사한 뒤 한 번의 실행 취소 항목으로 장면에 추가합니다. 파싱 중 장면이 바뀌면 전체 적용을 거부합니다.
- 상단 원격 상태 표시는 초록 ● 연결, 노랑 ! 연결 중·오류, 회색 ○ 연결 안 됨입니다. 표시를 누르면 자세한 상태를 볼 수 있습니다. 원격 메뉴에서 기기를 페어링합니다. 백그라운드 연결 유지를 켜고 서비스가 시작되면 화면을 닫아도 장면과 타임라인을 제어할 수 있습니다. 알림에서 연결을 중지할 수 있습니다. 안드로이드가 프로세스를 종료하면 메모리에 있던 재생 위치와 저장 시점이 사라질 수 있습니다. 인증된 원격 삭제는 승인 창 없이 실행되며 실행 취소할 수 있습니다. 연결이 끊기면 이전 명령을 재전송하지 않습니다.

가로 화면에서는 좌측 도구 모음과 우측 접이식 패널을, 세로 화면에서는 상단 도구 모음과 접이식 하단 패널을 제공합니다. 선택한 객체의 속성과 객체 목록은 각각 스크롤할 수 있습니다. 객체는 처음 원점에 생성되므로 겹친 경우 위치를 옮겨야 합니다.


## 객체와 그룹 편집

- 기본 큐브·구·일반 삼각형 메시의 생성, 선택, 복제, 삭제, 그룹화/해제를 지원합니다. 그룹을 선택하면 소속 객체를 함께 선택합니다.
- 객체 목록에서 부모·자식 계층을 펼치거나 접을 수 있습니다. 부모 지정·변경·해제는 월드 변환을 유지하며 순환이나 전단(shear)을 만들 수 있는 잘못된 변경은 거부합니다. 상위 숨김은 자손에 전파하되 개별 가시성 설정을 보존합니다.
- 그룹 이름·상위 그룹·객체 소속을 편집할 수 있습니다. 그룹 관리에서 이름 변경, 그룹 선택, 상위 그룹 변경, 선택 객체 이동, 그룹 해제(객체 유지)를 지원합니다. 기존 groupId는 자동으로 인식합니다. 중첩 그룹 선택과 관찰은 하위 그룹 객체를 포함하며 변환 부모 계층과 별개입니다. 원점 재설정과 피벗 설정은 v0.13.6부터 지원합니다. 활성 객체 원점 재설정 메뉴와 도구 모음의 피벗 메뉴를 사용합니다.
- query_scene의 groups 및 group_members(params.group_id)는 offset/limit 페이지 조회입니다. execute_scripts의 group_edit는 params.action=create/rename/move/assign/dissolve를 지원합니다. create에는 name,parent_id,object_ids,child_group_ids, rename에는 group_id,name, move에는 group_id,parent_id, assign에는 object_ids,group_id, dissolve에는 group_id가 필요합니다. null은 상위 그룹 또는 소속 없음입니다. 그룹당 편집 요청 ID 배열 최대 256개, 전체 그룹 최대 4096개, 깊이 64입니다. 별도 그룹 편집은 operation_id 추적 미지원입니다.
- 기즈모 자석은 월드 축 정렬 경계 상자(AABB)를 사용하므로 실제 곡면 접촉을 보장하지 않습니다.
- 객체별 재질은 기본 색 RGBA, 금속성, 거칠기, 발광 RGB를 지원하며 저장과 Undo/Redo에 포함됩니다. 금속성·거칠기·색 채널은 0-1, 발광은 0-100입니다. UV·텍스처·면별 재질은 아직 지원하지 않습니다.

## AI 원격 모델링

1. 앱의 원격 메뉴에서 등록한 기기를 페어링합니다. 화면을 닫고 사용하려면 백그라운드 연결 유지를 켭니다.
2. 설정에서 개발용 원격 스크립트 실행을 켭니다. 신규 설치 기본값은 OFF이며 사용자가 선택한 상태를 유지합니다. 일반 코드/검증 실패에는 유지하고 격리 비정상 종료나 안전성이 불확실한 오류에는 OFF로 저장합니다.
3. 등록된 기기가 둘 이상이면 MCP get_capabilities의 list_devices/select_device를 이용해 대상 기기를 명시합니다.
4. get_capabilities에서 기기가 지원하는 실제 기능과 한도를 확인합니다. query_scene은 요약과 페이지 조회를 제공하고, list의 params.fields로 필요한 객체 속성만 반환할 수 있습니다. execute_scripts.run의 target_ids는 생략하면 전체 스냅샷, 비어 있지 않은 배열이면 지정 객체와 조상 조회·지정 기존 객체만 변경, 빈 배열이면 기존 객체 접근 없이 새 메시 생성 전용입니다. 빈 범위 및 확장 한도는 기기 capability에 따라 사용하세요.
5. 코드 실행은 격리된 QuickJS JavaScript 환경에서 수행합니다. 새 메시 생성, 객체 조회/변환/재질/이름/삭제, 부모 지정·가시성 등의 지원 기능을 사용할 수 있습니다. 순차 배치, 코드 저장·조회·수정·Append/Replace/Update 및 이력 삭제를 지원합니다. 저장된 코드는 자동 실행되지 않습니다.

### 효율적인 장면 조회

- 먼저 query_scene.summary로 장면 규모를 확인하고 필요한 경우에만 list를 사용합니다.
- 예: request={action:"list",params:{offset:0,fields:["id","name"]},limit:25}
- 전체 객체를 분석해야 하면 기기 내부 model.list(["id","position"]) 등으로 계산하고 model.output에 요약만 반환합니다. 외부 조회와 내부 스냅샷은 별개입니다.
- 스냅샷 한도 오류 시 필요한 ID로 범위를 좁히거나 신규 생성만 할 때 지원 기기에서 target_ids:[]를 사용합니다. 기존 객체를 삭제할 필요가 없습니다.

### 원점 설정 예제

```javascript
const id = model.mesh("Triangle", [[4,2,3],[8,2,3],[4,6,3]], [0,1,2], {origin:"center"});
model.setMaterial(id, {
  baseColor:[0.2,0.4,0.8,1],
  metallic:0.2, roughness:0.45, emissive:[0,0,0]
});
model.output({created:id});
```

center는 경계 상자 중심을 원점으로 삼되 초기 월드 형상을 유지합니다. keep 또는 생략은 기존 로컬 좌표를 유지합니다. 이미 만들어진 메시에는 소급 적용하지 않습니다. model.list/get은 실행 시작 시 스냅샷을 기준으로 합니다. 모든 명령은 검증한 후 일괄 적용하며 실패 시 부분 적용하지 않습니다.

### 스크립트 실행 한도 설정

설정 → 스크립트 실행 한도에서 11개 항목을 변경하거나 기본값으로 되돌릴 수 있습니다. 기기별로 저장하며 다음 실행부터 적용됩니다. GPT가 변경할 수 없습니다.

| 항목 | 기본값 | 입력 상한 (100배) | 현재 엔진 상한 |
| --- | ---: | ---: | ---: |
| QuickJS (MiB) | 64 | 6400 | 128 |
| 정점 | 100000 | 10000000 | 250000 |
| 인덱스 | 600000 | 60000000 | 1500000 |
| 신규 메시 | 256 | 25600 | 512 |
| 변경 명령 | 2048 | 204800 | 4096 |
| 스냅샷 (MiB) | 8 | 800 | 16 |
| 내부 결과 (MiB) | 32 | 3200 | 64 |
| 실행 시간 (초) | 15 | 1500 | 30 |
| 코드 (KiB) | 32 | 3200 | 64 |
| 배치 | 8 | 800 | 16 |
| 대상 ID | 2048 | 204800 | 4096 |

입력 상한은 현재 처리 보장이 아닙니다. 실제 한도는 설정값·엔진 상한·메모리 예산 중 작은 값입니다. get_capabilities의 app_version 및 limit_settings에서 기본값·설정값·입력 상한·엔진 상한·유효값을 확인할 수 있습니다. 저장 실행은 별도 기존 제한이 적용됩니다.

### 현재 엔진 제한

| 항목 | 최대 |
| --- | --- |
| 일반 코드 / 저장 코드 | 64 KiB / 8 KiB |
| 내부 결과 | 최대 64 MiB, 동적 예산; 128 KiB 청크 최대 512개. 대형 메시의 packed float64/uint32 데이터는 Base64 JSON 봉투로 전달 |
| QuickJS 메모리 / 실행 | 동적 최대 128 MiB / 30초 |
| 실행당 정점 합계 / 인덱스 합계 | 250,000 / 1,500,000 (장면 합계 상한 1,000,000 / 3,000,000) |
| 일반 실행당 새 메시 / 변경 명령 / 배치 코드 | 512 / 4,096 / 16 (저장·재실행 메시 16, 저장 배치 4 유지) |
| 장면 스냅샷 | 고정 전체 객체 수 제한 없음, 동적 최대 16 MiB; 지정 ID 최대 4,096개 |
| 방향별 IPC 전송 / 호스트 대기 / 릴레이 스크립트 기한 | 25초 / 100초 / 110초 |
| 뷰포트 JPEG | 기존 640px/256 KiB, 별도 관찰 128-2048px/2 MiB; 다각도 최대 4장/합계 4 MiB |

결과는 청크 수신 확인과 전체 무결성 검증을 거칩니다. QuickJS heap과 스냅샷/결과는 기기 가용 Java heap 및 시스템 메모리에 따라 낮아질 수 있습니다. 실제 생성 가능량은 기하 형상 및 GPU/Undo 보유량에도 좌우됩니다. MCP 요청 본문 최대 512 KiB, WebSocket 메시지는 32 KiB 유지, 일반 코드/대상 배열은 지원 기기에서 최대 512 KiB 직렬화 payload를 8 KiB씩 업로드합니다. 구버전은 get_capabilities로 한도를 확인합니다.\n\n기본 결과는 created_count/updated_count/deleted_count와 최대 16개 생성 ID를 반환하며 created_ids_truncated로 생략 여부를 알립니다. return_ids:true는 수정·삭제 ID도 각각 최대 16개 미리 반환합니다. model.output 한도는 단일 8 KiB, 배치 합계 6 KiB입니다. 변경 명령/메시/정점/인덱스 상한 초과 시 전용 오류 코드, current/maximum, 함수명, 스크립트 인덱스를 반환합니다. 임의의 예외 메시지/원본 스택은 개인정보 보호를 위해 그대로 반환하지 않습니다.

진단 도구는 앱 PSS, Java heap, 장면 수치 및 최근 실행/검증/적용 시간을 반환합니다. FPS 및 격리 프로세스 heap은 미측정입니다. operation_id 기반 결과 조회는 기기별로 최근 32건/7일 동안 지원하며, 연결이 끊긴 작업은 unknown일 수 있습니다. 자동 재실행하지 않습니다. 화면 캡처와 별도 시점 관찰은 편집 화면이 활성화된 동안만 사용할 수 있습니다. 빈 params는 기존 640px 화면 캡처입니다. 확장 관찰 예: request={action:"capture",params:{max_dimension:2048,view:"iso",target_ids:["객체ID"]}}. group_id로 그룹을 지정할 수도 있습니다. view는 current/front/back/left/right/top/bottom/iso이며 Y-up 기준입니다. capture_multi의 params.views는 최대 4개 방향입니다. 지정 대상 및 자손의 월드 경계를 기준으로 프레이밍하되 주변 객체를 숨기지는 않습니다. 별도 오프스크린 카메라를 사용하여 사용자 카메라를 유지합니다. 다각도는 순차 촬영이며 원자적 장면 스냅샷이 아닙니다. 최대 해상도는 GPU 및 메모리에 따라 실패할 수 있습니다. 일반 파일 전송, 원격 import/export, render, manage_history는 아직 지원하지 않습니다.

- v0.13.5 지원 기기에서 model.mesh는 flat [x,y,z,...] 또는 [[x,y,z],...] 정점 배열을 허용합니다. setMaterial은 부분 재질 설정을 지원하고 미지정 속성은 보존합니다. model.list/get 및 query_scene에 vertexCount/indexCount(사용자 메시만, 기본 도형은 null)가 추가되었습니다. 실제 크기/월드 경계 API는 v0.13.7 예정입니다. 구형 get_scene의 30,000 bytes 응답 초과는 query_scene 사용 안내를 반환합니다. 구형 편집의 응답 초과는 편집 적용 여부를 구분합니다.

## 원점과 피벗 (v0.13.6)
- 원점은 월드 정점 산술 평균(mean), 월드 경계 중심(bounds), 월드 바닥 중심(bottom, Y-up), 지정 월드 좌표(custom)로 변경한다. 월드 정점·직접 자식의 변환 보정으로 기존 월드 형상을 보존한다. 기본 큐브/구의 원점이 실제로 이동하면 동일 렌더링 메시로 변환한다. 공유 메시의 다른 객체는 그대로 둔다. 특이 변환·좌표/메모리 제한에 걸리면 거부한다.
- 피벗은 선택 원점 평균(median), 개별 선택 루트 원점(individual), 활성 객체(active), 지정 월드 좌표(custom)를 지원한다. 활성 객체 미지정 시 ID 정렬 첫 객체 사용. 부모와 자식이 동시에 선택되면 선택된 조상으로 한 번만 변환한다. TRS로 표현할 수 없는 shear 변환은 거부한다. 피벗은 장면 저장/Undo에 포함한다.
- query_scene: action=origin, params={object_id}; action=pivot (빈 params). 원격 변경은 execute_scripts의 action=transform_edit, params.action=reset_origin(object_id,mode,point), set_pivot(mode,point), transform(object_ids,mode,axis,amount,active_id). point는 월드 [x,y,z], reset_origin의 자동 모드는 null; active_id는 선택 ID 또는 null. transform의 축 0/1/2는 X/Y/Z, move는 월드 단위, rotate는 도, scale은 자연로그 크기 배율(-4..4). 최대 256 ID, 기존 객체 편집 전용 API이며 스크립트 실행 한도와 별도이다. operation_id 추적 미지원. 원격 스크립트 허용 필요.
- 오프스크린 캡처 픽셀 행 중복 반전 제거(실기기 재검증 필요). 스크립트 요청의 code_too_large/batch_limit/target_limit에 current/maximum/unit 포함, flat/nested 메시 개수 검사 순서 통일.

## 장면 저장 및 GLB

- 내부 메시 위치/법선은 불변 packed DoubleArray, 인덱스는 IntArray이며 GPU는 UINT32를 사용합니다. Undo/Redo 및 복제는 메시 데이터를 공유합니다. 저장은 AtomicFile 기반 packed binary와 JSON metadata이며 이전 JSON v1/v2도 읽습니다.
- GLB 가져오기는 로컬 정적 삼각형 메시, indexed/non-indexed 정점, 노드 TRS/matrix 변환 bake, 법선 및 기본 PBR 재질을 지원합니다. 여러 primitive는 하나의 편집 그룹으로 들어갑니다.
- 구조 상한은 파일 128 MiB, 1,024 primitive, 장면 합계 100만 정점/300만 인덱스, 노드 2,048개/깊이 128입니다. 실제 한도는 입력·기기 메모리·현재 장면 및 Undo 예산에 따라 더 작아질 수 있습니다.
- 텍스처, 외부 URI, 미지원 확장, 스킨, 애니메이션, 모프 타깃, 비삼각형 모드는 지원하지 않습니다. 가져오기는 작업 스레드에서 진행하며 취소 및 검증 실패 시 장면을 보존합니다.
- 대형 GLB 실기기 GPU 성능, 100만 정점 처리, 저장/복원 및 Undo 회귀는 추가 검증 대상입니다.

## 최신 검증 현황

v0.13.5 Android JVM 테스트 112/112 및 릴레이 10/10 통과, 동일 서명 APK 빌드 완료. 중첩 그룹 저장·복원·Undo와 부분 재질/flat 정점/메시 통계/그룹 요청 및 조회 오류를 검증. v0.13.5 운영 배포 및 실기기 확인 완료(그룹/부분 재질/정점 배열/장면 조회/최소 실행 한도). 캡처 상하 반전 발견, 스냅샷/결과/heap 초과 미검증. v0.13.4 Android JVM 테스트 109/109 및 릴레이 10/10 통과. 설정 상한과 유효 한도, 월드 경계 포커스, 다각도 전송 형식 검증. 실제 오프스크린 GPU는 미검증이며 운영 릴레이 파일 전송이 보안 검사에서 차단되어 기존 버전을 유지했습니다. v0.13.3 Android JVM 테스트 106/106 및 릴레이 10/10 통과. JVM에서 4,096개 일괄 재질 변경/Undo, 512개 메시와 16개 배치, 250,000 정점/1,500,000 인덱스 packed 정밀도 및 64 KiB 코드를 검증했습니다. 실제 기기의 최대 IPC·GPU·장시간 작업은 미검증입니다. v0.13.2 Android JVM 테스트 102/102 및 릴레이 테스트 10/10 통과. 1,000개 객체 스냅샷 분석·빈 범위 생성·기존 객체 변경 거부를 JVM에서 검증했습니다. 새 앱의 실제 Binder 입력 분할은 실기기 미검증입니다. v0.13.1 Android JVM 테스트 101/101, 릴레이 테스트 10/10 통과. 동일한 서명으로 빌드 및 배포했고 기기 1에서 원점 center/keep, 약 812 KiB·1.24 MiB 결과의 생성, 19,998 정점 성공 및 20,001 정점 거부를 확인했습니다. 테스트 객체를 삭제한 뒤 기존 장면 개수도 복원됐습니다. 16 MiB 전체 조립은 JVM 테스트로 확인했으며 실제 16 MiB Binder 전송은 아직 미검증입니다. 건담 258개 부품의 재질 변경과 실제 화면 확인은 성공했습니다.

## 빌드

JDK 17, Android SDK Platform 35, Build Tools 34.0.0, Gradle wrapper 8.9를 사용합니다. Ubuntu의 프로젝트 루트에서 기존 도구 경로를 이용하는 예제입니다.

```sh
export JAVA_HOME="$PWD/../blender-mcp-tools/jdk"
export ANDROID_HOME="$PWD/../blender-mcp-tools/sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export GRADLE_USER_HOME="$PWD/../blender-mcp-tools/gradle"
export ANDROID_USER_HOME="$PWD/../blender-mcp-tools/android-user"
./gradlew --offline testDebugUnitTest assembleDebug
```

기본 출력은 app/build/outputs/apk/debug/app-debug.apk입니다. 최신 빌드 파일은 Ubuntu의 ../files/blender-mcp-v0.13.5-debug.apk입니다. 운영 릴레이는 v0.13.5 상태입니다. v0.13.6 배포는 별도입니다. 기존 앱 업데이트에는 동일한 서명 인증서가 필요합니다. 기기에 직접 설치하는 단계는 별도입니다.

## 문서

- [PLAN.md](PLAN.md): 현재 사양과 요구사항, 단기·장기 개발 계획
- [CHANGELOG.md](CHANGELOG.md): 버전별 구현, 검증 및 배포 이력
- [PROTOCOL.md](PROTOCOL.md): 통신 및 API 상세 규약


### v0.13.7 공간 분석 (개발 후보)

query_scene 요청의 action / params:
- bounds: object_id. local/world min, max, size (X/Y/Z, Y-up).
- group_bounds: group_id. 하위 그룹 멤버 포함; 빈 그룹의 world는 null.
- distance: object_a, object_b. origin_distance, bounds_distance, bounds_intersect (접촉 포함). 실제 메시 교차는 검증하지 않는다.
- mesh_stats: object_id. vertices, triangles, surface_area, signed_volume_estimate, watertight_verified=false. 열린 메시의 부피를 보장하지 않는다.
- spatial_search: min/max (3차원 배열), mode=intersects|contained, visible_only=true, offset=0, 최상위 limit=1..50. 검색은 후보 페이지 단위이며 빈 items라도 next_offset이 있으면 계속 조회한다. 정점/인덱스 방문량은 요청당 200만으로 제한된다.

이 기능은 spatial_query capability를 지원하는 앱과 릴레이가 모두 필요하다. 릴레이의 server.py와 신규 spatial.py가 같은 릴리스여야 한다. 숨겨진 객체를 변환하면 object_hidden 오류가 반환된다.


### v0.13.8 성능 개선 (개발 후보)

월드 행렬 및 유지 메시 집계를 재사용하고 공간 조회를 UI 스레드에서 분리한다. 조회 중 장면이 바뀌면 scene_changed, 동시 조회는 spatial_busy를 반환하며 재요청할 수 있다. get_diagnostics.summary는 최근 공간 분석 경과 시간(ms)과 현재/Undo/Redo 유지 메시의 보수적 packed 바이트 집계도 제공한다. 측정값은 GPU 전체 메모리 또는 FPS가 아니다. 기존 기하·이력 한도 유지.
