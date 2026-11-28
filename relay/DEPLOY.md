# Oracle 초기 설치·운영 배포 절차

아래 첫 절은 초기 설치와 외부 노출 설정용입니다. 기존 릴레이의 코드 업데이트에는 뒤의 검증된 업데이트 절차를 사용합니다. Chess Mine, Caddy, 터널·플러그인은 별도 요청 없이 변경하지 않습니다.

1. 별도 서비스 계정 또는 최소 권한 `opc`의 별도 디렉터리에 소스와 호환 Python 3.12 / MCP SDK 2.3.0 환경을 준비합니다. 기존 공유 venv를 변경하지 마세요. 메모리 가용량과 프로세스 RSS를 사전 측정하고 1워커만 사용합니다. `BLENDER_MCP_STATE_DIR`은 소유자 전용 0700, DB는 0600이어야 하며 서버가 검사합니다. 백업에도 민감한 토큰 해시가 포함됩니다.
2. 별도 `BLENDER_MCP_CLIENT_TOKEN`을 충분한 난수로 생성하고 보호된 환경 파일 또는 systemd credential에서 전달합니다. 터널의 `mcp.extra_headers`와 발견 요청용 `mcp.discovery_extra_headers`에 `X-Blender-Relay-Auth`를 **비밀 참조**로 설정할 수 있는지 현재 설치된 tunnel-client에서 확인합니다. 실제 값은 파일의 0600 권한을 확인하고 명령 인자, 채팅, 로그에 기록하지 않습니다. 이 헤더는 ChatGPT 사용자 인증을 대체하지 않으며, 터널의 워크스페이스 접근권·별도 터널 ID와 제한된 런타임 키가 필요합니다.
3. 전용 서비스에서 `python relay/server.py` 실행. 서버는 127.0.0.1:18777과 1워커로 고정, 액세스 로그와 proxy_headers를 끕니다. 종료·재시작 정책과 리소스 한도를 기존 서비스에 영향이 없도록 검토합니다. 먼저 로컬 테스트 및 인증 없는 `/mcp` 거부를 확인하고, 터널의 discovery와 `get_scene`을 실제로 검증합니다. 접근 권한이 확정될 때까지 인터넷 프록시는 추가하지 않습니다.
4. 관리자 로컬에서 동일한 `BLENDER_MCP_STATE_DIR`로 `python relay/admin.py issue`를 실행하면 5분간 한 번 쓸 코드를 표시합니다. `status`는 등록 유무, `list`는 기기 ID/이름 목록, `revoke 기기ID`는 지정한 기기만 폐기합니다. `issue --name 이름`은 기존 등록을 유지하고 새 일회용 코드를 발급합니다. 코드·토큰·키는 채팅이나 로그에 남기지 않습니다.
5. root가 현재 Caddyfile을 백업한 뒤 기존 `handle /chessmine/*` 및 fallback을 유지하면서 다음 두 경로만 기존 사이트에 추가하는 것을 검토합니다. 기존 핸들 순서/충돌은 전체 설정으로 검증해야 합니다:

```caddy
handle /blender-mcp/pair {
    uri strip_prefix /blender-mcp
    reverse_proxy 127.0.0.1:18777
}
handle /blender-mcp/ws {
    uri strip_prefix /blender-mcp
    reverse_proxy 127.0.0.1:18777
}
```

`/mcp`, `/blender-mcp/mcp`, 다른 경로가 외부에서 접근 불가인지 음성 테스트합니다. 실제 전체 Caddyfile로 `caddy validate --config ...`를 수행하고 기존 chessmine 경로와 인증서 설정을 확인한 후에만 reload합니다. 실패 시 백업 설정을 검증해 복구하고 기존 서비스 응답을 재확인합니다. Caddy access log에서 인증 헤더·요청 본문을 기록하지 않도록 검토합니다.
6. 별도 Secure MCP Tunnel 및 개인 플러그인의 조직/워크스페이스 권한을 확인하고 읽기 전용 호출부터 실기기에서 단계별 검증합니다. 기존 터널 ID, 자격 증명, 구성은 재사용하거나 덮어쓰지 않습니다. 원격 삭제 승인과 토큰 폐기 중 연결 종료, WSS 재연결, 프로세스 재시작, 기존 서비스 안정성 및 RSS를 확인합니다. 기기 로컬 해제만으로 서버 권한이 폐기되지 않으므로 관리자 `revoke`도 실행합니다.

Caddy가 신뢰하는 요청 경로, TLS, 토큰 저장 및 동시성에 대한 별도 보안 검증 전까지 프로덕션 배포 준비 완료로 간주하지 않습니다.

## Ubuntu 터미널 한 줄 릴레이 배포 (2026-11-28)

릴레이 코드를 바꾼 뒤 Ubuntu 저장소 루트에서 다음 한 줄을 실행하면 로컬 구문 검사·릴레이 테스트·전송·Oracle 백업·재시작·헬스 검사를 진행합니다. `--check`는 전송 없이 로컬 검증만 합니다.

```bash
./relay/deploy_oracle.py
```

```bash
./relay/deploy_oracle.py --check
```

```bash
bmcp-deploy --check-remote
```

`--check-remote`는 실제 배포와 같은 고정 SSH 경로로 후보를 보내지만 Oracle에서 구문·모듈 검증만 하고 운영 파일 교체와 서비스 재시작은 하지 않습니다.

스크립트는 현재 `app/build.gradle.kts`의 `versionName`을 릴리스 라벨로 사용하고 `server.py`, `capture.py`, `spatial.py`를 패키징합니다. 세 파일 해시가 운영본과 같으면 Oracle에서 no-op 처리해 백업이나 재시작을 하지 않습니다. 로컬 파일 변경만으로 자동 실행되지는 않습니다.

전송에는 `~/.ssh/blender-mcp-deploy`의 전용 SSH 키를 쓰며 서버 호스트 지문도 고정 확인합니다. Oracle의 `opc` `authorized_keys` 항목은 배포 수신기만 강제 실행하고 PTY·포트·에이전트 전달을 금지합니다. 수신기는 허용된 세 파일과 manifest만 받고, 크기·SHA-256·Python 구문·격리된 모듈 불러오기를 검증합니다. 운영 백업은 0700 디렉터리와 0600 파일로 만들며, 사용 가능한 메모리가 128 MiB 미만이면 적용하지 않습니다.

적용 후에는 인증된 MCP 도구 목록 조회, 무인증 localhost `/mcp`의 401, 서비스 메모리 제한 및 서비스 상태를 검사합니다. 검사 실패 시 백업을 복구하고 기존 릴레이를 다시 시작합니다. 이 경로는 Caddy, DB, 다른 서비스, 터널, 기기 장면을 변경하지 않습니다. GitHub push나 Actions도 사용하지 않습니다.

2026-11-28 설치 시 전용 키의 원격 강제 명령을 빈 입력으로 확인했습니다(입력 거부, 임의 셸 미실행). 기존 `opc`의 `NOPASSWD: ALL` 권한은 바꾸지 않았습니다. SSH 인증 파일의 기존 백업은 `/home/opc/.ssh/authorized_keys.pre-blender-deploy-20261128T062348Z`입니다. 로컬 비밀 키는 `/home/kimsihoo/.ssh/blender-mcp-deploy`에 0600으로 저장되며 저장소에는 포함하지 않습니다.

v0.13.5 운영 배포 백업은 `/home/opc/blender-mcp-relay/backup-v0135-20261127T112447Z/`입니다. 서비스 재시작, 인증된 15개 도구 발견, 무인증 401, 등록 기기 2개 유지를 확인했습니다.

자동화 설정 점검 중 현재 로컬 `0.13.6-dev` 소스가 운영본과 달라 배포 경로가 실행됐습니다. 헬스 판정이 시작 직후 응답을 놓쳐 백업 파일로 되돌렸고, 이후 운영 해시, 서비스 `active`, 인증된 도구 15개, 등록 기기 2개를 확인했습니다. 0.13.6은 운영 배포 완료로 간주하지 않습니다. 수신기의 시작 대기·롤백 상태 판정을 보완했으며, 이후 점검에는 `--check`를 사용합니다.
