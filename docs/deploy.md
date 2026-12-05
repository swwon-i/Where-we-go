# 서버 한 대에 올리기

리눅스 서버 한 대에 지금 Docker Compose 를 그대로 올린다. 앞에 Caddy 가 HTTPS 를 맡고,
매일 22:00 cron 이 인허가 원본을 받아 적재한다.

```
인터넷 ──443──▶ Caddy ──▶ server:8080 ──▶ db:5432
                (인증서 자동)   (밖에 안 열림)   (127.0.0.1 만)
cron 22:00 ──▶ etl 컨테이너: fetch → ingest

main 푸시 ──▶ GitHub Actions: 테스트 → 이미지 빌드 → GHCR ──SSH──▶ 서버: pull · 마이그레이션 · 재시작
```

서버는 이미지를 **빌드하지 않고 받기만 한다**. 빌드(Gradle·npm)는 Actions 에서 한다 — [자동 배포](#자동-배포-github-actions).

**1번(서버 만들기)만 업체마다 다르고, 3번부터는 완전히 같다.** 처음이면 반나절쯤 걸리는데
대부분 콘솔 클릭과 명령어 붙여 넣기다.

## 0. 사양

| | 값 | 이유 |
|---|---|---|
| 메모리 | **2GB** + 스왑 2GB | 평소 DB ~0.3GB + 서버 ~0.4GB. 적재가 돌 때 ETL 이 0.28GB 더 쓴다 (잰 값, 나눠 읽기 전에는 1.4GB 였다) |
| 디스크 | **30GB** | DB 약 2.3GB. raw 는 최근 7회차만, 검수 기록은 30회차만 남는다 |
| OS | Ubuntu 24.04 LTS | |
| CPU | **x86 (amd64)** | 서버 이미지를 Actions 에서 `linux/amd64` 로만 빌드한다. ARM 서버라면 deploy.yml 의 `platforms` 에 `linux/arm64` 를 더한다 |

예전에는 서버에서 이미지를 빌드했고, 그때 Gradle·npm 이 2GB 를 넘겨 스왑으로 밀렸다.
지금은 빌드를 Actions 로 옮겨서 서버는 받은 이미지를 띄우기만 한다. 스왑은 적재(ETL)가 겹칠 때를 위해 그대로 잡는다.

## 1. 서버 만들기

### Google Cloud (Compute Engine)

신규 고객은 **$300 크레딧 · 90일** 을 받는다. 체험이 끝나도 자동으로 유료 전환되지 않고 리소스가 멈추므로,
모르는 사이에 청구되는 일이 없다. (요금·혜택은 바뀔 수 있으니 콘솔에서 확인할 것)

1. 프로젝트를 만들고 결제 계정을 연결한다(카드 확인이 필요하다). **Compute Engine API** 를 사용 설정한다
2. Compute Engine → VM 인스턴스 → 인스턴스 만들기
   | | 값 |
   |---|---|
   | 리전 | `asia-northeast3` (서울) |
   | 머신 유형 | **e2-small** (2GB) |
   | 부팅 디스크 | Ubuntu 24.04 LTS · **30GB** · 균형 있는 영구 디스크 |
   | 방화벽 | **HTTP 트래픽 허용** · **HTTPS 트래픽 허용** 체크 |
3. 외부 IP 를 고정으로 바꾼다 — VPC 네트워크 → IP 주소 → 그 VM 의 임시 주소를 **고정 주소로 승격**.
   안 하면 VM 을 껐다 켤 때 주소가 바뀌고 도메인·카카오 등록을 다시 해야 한다
4. 접속은 콘솔의 **SSH** 버튼이면 된다(키를 따로 만들지 않아도 된다)

> SSH(22) 는 기본 방화벽 규칙이 전체에 열려 있다. 좁히려면 VPC 네트워크 → 방화벽에서
> `default-allow-ssh` 의 source 를 내 IP 로 바꾼다.

**5432 와 8080 은 열지 않는다.** 열 포트는 80 과 443 뿐이다.

### AWS (EC2)

1. EC2 → 인스턴스 시작 — Ubuntu 24.04, **t3.small**, 스토리지 30GB gp3, 키 페어 새로 만들기(.pem 보관)
2. 보안 그룹 인바운드
   | 포트 | 소스 |
   |---|---|
   | 22 (SSH) | **내 IP** 만 |
   | 80 (HTTP) | 0.0.0.0/0 — 인증서 발급과 https 로 넘기기 |
   | 443 (HTTPS) | 0.0.0.0/0 |
3. 탄력적 IP 를 받아 연결한다. 재시작해도 주소가 바뀌지 않는다
4. 접속은 `ssh -i where-we-go.pem ubuntu@<탄력적 IP>`

### Oracle Cloud (상시 무료)

ARM(Ampere) 인스턴스가 기간 제한 없이 무료다. 다만 서울 리전은 자리가 없어 생성이 실패하는 일이 잦다.
Ubuntu 24.04 · 2GB 이상으로 만들고, **인그레스 규칙에 80·443 을 직접 추가**한다(기본은 22 만 열린다).
Ubuntu 이미지는 호스트 방화벽(iptables)도 켜져 있어 `sudo iptables -I INPUT -p tcp --dport 443 -j ACCEPT` 같은 설정이 추가로 필요하다.

## 2. 도메인

- 도메인이 있으면 A 레코드를 서버의 고정 IP 로
- 없으면 **sslip.io** — IP `3.35.1.2` 라면 `3-35-1-2.sslip.io` 가 그 IP 를 가리킨다. 가입 없이 HTTPS 인증서도 받는다

카카오 개발자 콘솔 → 내 애플리케이션 → **플랫폼 > Web** 에 `https://도메인` 을 추가한다. 빠뜨리면 지도만 안 뜬다.

## 3. 서버 준비 (SSH)

콘솔의 SSH 버튼(Google Cloud)이나 `ssh -i where-we-go.pem ubuntu@<고정 IP>`(AWS)로 접속한 뒤:

```bash
# 시간대 — cron 의 22:00 이 한국 시각이 되도록
sudo timedatectl set-timezone Asia/Seoul

# 스왑 2GB
sudo fallocate -l 2G /swapfile && sudo chmod 600 /swapfile
sudo mkswap /swapfile && sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab

# Docker (공식 저장소). compose 는 v2.24 이상이어야 한다 — docker-compose.prod.yml 이 !reset 을 쓴다
curl -fsSL https://get.docker.com | sudo sh
sudo usermod -aG docker $USER && exit        # 다시 접속해야 그룹이 먹는다
```

## 4. 코드와 설정

다시 접속해서:

```bash
git clone https://github.com/swwon-i/Where-we-go.git && cd Where-we-go
nano .env
```

`.env` (저장소 루트, git 에 들어가지 않는다):

```bash
# 이 두 파일을 합쳐 쓴다 — 모든 docker compose 명령과 일일 실행이 따른다
COMPOSE_FILE=docker-compose.yml:docker-compose.prod.yml

WWG_DOMAIN=3-35-1-2.sslip.io
WWG_DB_PASSWORD=<길고 무작위인 값>
WWG_KAKAO_JS_KEY=<카카오 JavaScript 키>
WWG_ADMIN_LOGIN_IDS=<관리자 아이디>

# 선택. 일일 실행이 끝날 때 결과를 보내고, 핑이 안 오면 healthchecks.io 가 알린다
WWG_HEALTHCHECK_URL=https://hc-ping.com/<uuid>
```

비밀번호는 서버에서 `openssl rand -base64 24` 로 만들면 된다. **공백과 따옴표만 피한다** —
ETL 이 쓰는 접속 문자열에 그대로 들어가기 때문이다(`/ + = @ :` 는 괜찮다).

`WWG_DB_PASSWORD` 는 **DB 를 처음 만들 때만** 들어간다. 나중에 바꾸려면 DB 안에서 `ALTER USER` 로 바꾸고 `.env` 도 맞춘다.

## 5. 데이터 옮기기

그래프 빌드(OSM 보행망, 시각표, 버스)는 원본 340MB 와 OSMnx 가 필요해 서버에서 하지 않는다.
**로컬 DB 를 통째로 덤프해 옮긴다.** raw 는 다시 만들 수 있으니 빼고 뜬다.

로컬(Windows, Git Bash):

```bash
export MSYS_NO_PATHCONV=1          # Git Bash 가 컨테이너 안 경로를 윈도우 경로로 바꾸지 않게
docker exec wwg-db sh -c 'pg_dump -U "$POSTGRES_USER" -d wherewego -Fc --exclude-table-data=poi_raw -f /tmp/wwg.dump'
docker cp wwg-db:/tmp/wwg.dump ./wwg.dump                          # 약 170MB
# Google Cloud:  gcloud compute scp ./wwg.dump <VM 이름>:~/ --zone <영역>
#                (콘솔 SSH 창 오른쪽 위 톱니 > 파일 업로드 도 된다)
# AWS:           scp -i where-we-go.pem ./wwg.dump ubuntu@<고정 IP>:~/
```

서버:

```bash
cd ~/Where-we-go
docker compose up -d db                                   # 빈 DB (PostGIS 포함)
docker compose cp ~/wwg.dump db:/tmp/wwg.dump
docker compose exec db pg_restore -U wherewego -d wherewego --no-owner /tmp/wwg.dump    # 약 1분
docker compose exec db psql -U wherewego -d wherewego -c "select count(*) from poi"     # 646,848 근처
rm ~/wwg.dump
```

(로컬에서 빈 PostGIS 컨테이너로 같은 복원을 해 봤다 — 오류 없이 52초, POI · 그래프 · 마이그레이션 V11 · staging 전부 들어왔다.)

마이그레이션 기록(`flyway_schema_history`)도 같이 오므로 Flyway 를 다시 돌릴 필요가 없다.
나중에 새 마이그레이션이 생기면 `docker compose --profile migrate run --rm flyway`.

## 6. 띄우기

서버 이미지는 GHCR 에 있다. 처음 한 번은 [자동 배포](#자동-배포-github-actions) 설정을 마친 뒤
GitHub → Actions → **Deploy** → *Run workflow* 로 띄운다(받기 · 마이그레이션 · 재시작을 다 한다). 그다음:

```bash
docker compose ps                   # db · server · caddy 가 Up
docker compose logs -f caddy        # "certificate obtained successfully" 가 보이면 HTTPS 준비 끝
```

`https://도메인` 을 연다. 지도 · 장소 검색 · 가입 · 방 · 행렬을 차례로 확인한다.

## 7. 매일 22:00 갱신

```bash
docker compose --profile etl build etl
etl/run_daily.sh; tail -40 etl/out/logs/ingest-$(date +%Y%m%d).log       # 한 번 손으로
etl/install_cron.sh                                                       # cron 등록 (22:00)
```

손으로 컨테이너를 직접 부를 때는 **`--user` 를 붙인다** — 이미지의 기본 사용자(uid 1000)가 서버 계정과
다르면 받은 파일을 `csv/` 에 쓰지 못한다.

```bash
docker compose --profile etl run --rm --user "$(id -u):$(id -g)" etl etl.fetch --source all
```

처음 손으로 돌리면 원본 두 파일(약 209MB)을 받는데, 서버에는 `csv/` 가 비어 있으므로
"기존 없음 → 새 파일" 로 받고, 적재는 로컬에서 옮겨 온 회차와 비교해 신규·폐업 전환을 센다.

## 운영

| | |
|---|---|
| 코드 갱신 | **main 에 푸시하면 저절로** — CI 통과 → 이미지 → 서버. 손으로 다시 돌리려면 Actions → Deploy → *Run workflow* |
| 되돌리기 | 서버 `.env` 에 `WWG_SERVER_TAG=<이전 커밋 SHA>` → `docker compose up -d server`. 다음 배포 전에 그 줄을 지운다. 3일 지난 이미지는 배포 때 서버에서 지워지지만 GHCR 에 남아 있어 다시 받는다 |
| 그래프 갱신 | 아래 참조. **`git pull` 로는 안 바뀐다** — 그래프는 코드가 아니라 DB 에 있다 |
| 로그 | `docker compose logs --tail 100 server` · 적재는 `etl/out/logs/` |
| 적재 기록 | 관리자 화면 `/#/admin` 또는 `ingest_run` 테이블 |
| 재부팅 | db · server · caddy 는 `restart: unless-stopped` 라 저절로 뜬다. cron 도 그대로 |
| 백업 | 5번의 `pg_dump` 를 cron 에 걸거나 EBS 스냅샷 |
| 비용 | 2GB 서버가 어디든 월 $13~20 + 디스크 몇 달러. **안 쓸 때는 인스턴스를 중지**하면 컴퓨팅 요금이 멈추고 디스크·고정 IP 만 남는다. Google Cloud 체험판이면 크레딧에서 빠진다 |
| 예산 알림 | 처음 만들 때 **예산 알림을 걸어 둔다** — Google Cloud: 결제 → 예산 및 알림, AWS: Budgets |

### 그래프만 갱신하기

적재(`etl/ingest`)는 서버가 매일 돌리지만 **그래프는 아니다**. 노선·역이 바뀌거나
빌드 코드(`etl/subway_timing.py` 등)를 고쳤으면 로컬에서 다시 빌드해 그 테이블만 옮긴다.
5번처럼 DB 를 통째로 옮기면 서버의 계정·방·적재 기록까지 덮어쓰므로 쓰지 않는다.

로컬:

```bash
python -m etl.build_graph                 # 약 2~3분. "좌표 미매칭 0" 인지 본다
export MSYS_NO_PATHCONV=1
docker exec wwg-db sh -c 'pg_dump -U "$POSTGRES_USER" -d wherewego -Fc \
  -t graph_build -t graph_node -t graph_edge -t transit_stop -t transit_route \
  -f /tmp/graph.dump'
docker cp wwg-db:/tmp/graph.dump ./graph.dump      # 약 13MB
# Google Cloud:  gcloud compute scp ./graph.dump <VM 이름>:~/ --zone <영역>
```

서버:

```bash
cd ~/Where-we-go
docker compose cp ~/graph.dump db:/tmp/graph.dump
docker compose exec db pg_restore -U wherewego -d wherewego \
  --no-owner --clean --if-exists /tmp/graph.dump
docker compose restart server              # 그래프를 메모리에 들고 있다. 다시 읽게 한다
rm ~/graph.dump
```

`--clean` 이 다섯 테이블을 지우고 다시 만든다. 방·계정은 다른 테이블이라 그대로다.
참가자의 출발지는 `graph_node` 를 외래키 없이 가리키므로 지워지지 않고,
빌드가 바뀐 것만 표시됐다가 다음 계산 때 알아서 다시 붙는다(재스냅).

확인. 들어왔는지는 DB 에 묻는 것이 확실하다 — HTTP 를 거치지 않는다:

```bash
docker compose exec db psql -U wherewego -d wherewego -c \
  "SELECT s.name, count(*) FROM graph_edge e
   JOIN graph_build b ON b.id = e.build_id AND b.is_active
   JOIN graph_node n ON n.id = e.from_node_id
   JOIN transit_stop s ON s.id = n.stop_id
   WHERE e.kind = 'RIDE' AND s.name = '회기' GROUP BY s.name"
```

경로까지 보려면 **공개 서버에서는 `localhost:8080` 을 부르면 안 된다** —
`docker-compose.prod.yml` 이 그 포트를 지웠고 Caddy 의 443 만 열려 있다.
컨테이너 망 안에서 직접 부르는 쪽이 도메인·인증서와 무관해 편하다:

```bash
docker compose exec caddy wget -qO- \
  'http://server:8080/api/v1/routes?from=%EC%B2%AD%EB%9F%89%EB%A6%AC&to=%ED%9A%8C%EA%B8%B0&departureHour=19'
```

**역 이름은 퍼센트 인코딩해야 한다.** 한글을 그대로 쿼리에 넣으면 톰캣이 400 을 준다
(`%EC%B2%AD%EB%9F%89%EB%A6%AC` = 청량리, `%ED%9A%8C%EA%B8%B0` = 회기).

## 자동 배포 (GitHub Actions)

| 워크플로 | 언제 | 하는 일 |
|---|---|---|
| [`ci.yml`](../.github/workflows/ci.yml) | 모든 푸시 · PR | 서버 `gradlew test` · ETL `pytest` · 웹 `vite build`. 테스트 DB 는 빈 PostGIS + 마이그레이션 |
| [`deploy.yml`](../.github/workflows/deploy.yml) | main 의 CI 가 통과하면 | 이미지 빌드 → `ghcr.io/swwon-i/where-we-go-server:{SHA, latest}` → SSH 로 서버에서 git 맞추기 · pull · Flyway · 재시작 · 헬스 확인. 실패하면 직전 이미지로 자동 롤백 |

CI 의 DB 에는 그래프·POI 가 없다. 그것이 있어야 하는 테스트(행렬, 역 이름 출발지, POI 북마크)는
**건너뛰고**(`TestData.assume…`), 데이터가 든 로컬 DB 에서만 돈다. 그래프를 바꾸는 코드는 로컬에서 테스트를 돌리고 푸시한다.

### 처음 한 번: SSH 키와 Secrets

Actions 가 서버에 들어갈 **배포 전용 키**를 만든다. 개인 키는 GitHub Secrets 에만 두고 다른 데 쓰지 않는다.

1. 로컬(PowerShell)에서 키를 만든다. 암호(passphrase)는 비워 둔다 — Actions 가 입력할 수 없다
   ```powershell
   ssh-keygen -t ed25519 -C github-actions-deploy -f $HOME\.ssh\wwg_deploy
   ```
2. 서버(SSH)에서 공개 키를 등록하고, 서버의 호스트 키를 뽑는다
   ```bash
   echo '<wwg_deploy.pub 의 한 줄>' >> ~/.ssh/authorized_keys
   echo "<고정 IP> $(cut -d' ' -f1,2 /etc/ssh/ssh_host_ed25519_key.pub)"   # → DEPLOY_KNOWN_HOSTS
   whoami                                                                # → DEPLOY_USER
   ```
   호스트 키를 서버에서 직접 뽑아 두면 Actions 가 엉뚱한 서버에 붙는 일(중간자)을 막는다.
3. GitHub 저장소 → Settings → Secrets and variables → Actions → *New repository secret*

   | 이름 | 값 |
   |---|---|
   | `DEPLOY_HOST` | 서버 고정 IP |
   | `DEPLOY_USER` | 2번의 `whoami` |
   | `DEPLOY_SSH_KEY` | `wwg_deploy`(개인 키) 파일 내용 전체 — `-----BEGIN` 부터 `END-----` 줄까지 |
   | `DEPLOY_KNOWN_HOSTS` | 2번에서 뽑은 한 줄 |

   GHCR 로그인은 따로 필요 없다. 작업마다 나오는 `GITHUB_TOKEN` 으로 서버에서 로그인하고, 끝나면 로그아웃한다.
4. 서버의 저장소는 **main 에, 고친 파일 없이** 둔다. 배포는 fast-forward 로만 받으므로, 서버에서 파일을 고쳐 두면 거기서 멈춘다(덮어쓰지 않는다)
5. SSH(22) 는 GitHub 러너가 들어올 수 있어야 한다. 러너 IP 는 매번 바뀌므로 `default-allow-ssh` 를 내 IP 로 좁혔다면 배포가 막힌다

### 배포가 실패하면

Actions 로그의 `── 코드` / `── 이미지` / `── 마이그레이션` / `── 재시작` / `── 헬스 확인` / `── 자동 롤백` 중 어디서 멈췄는지 본다.

**헬스 확인이 150초 안에 통과하지 못하면 직전에 돌던 server 이미지로 저절로 되돌린다.**

- 재시작 전에 돌고 있던 컨테이너의 이미지를 **ID 로** 잡아 `:rollback` 태그를 붙여 둔다. `latest` · SHA 태그는
  pull 로 이미 새 이미지를 가리키므로 쓸 수 없다. 로컬 태그라 GHCR 에서 다시 받지 않는다
- 되돌린 뒤에도 헬스 확인을 다시 하고, 결과와 상관없이 **배포는 실패로 남긴다**. 서비스가 살아났어도
  main 의 최신 커밋은 운영에 없다는 뜻이다. 고쳐서 다시 푸시하면 정상 배포된다
- **되돌리는 것은 server 이미지뿐이다.** Flyway 마이그레이션은 되돌리지 않는다(앞으로만 간다). 그래서
  마이그레이션은 컬럼 · 테이블을 **더하는** 쪽으로만 쓴다 — 지우거나 이름을 바꾸면 이전 이미지가 새 스키마에서
  깨져 롤백도 실패한다. 그런 변경은 "새 컬럼 추가 → 코드 전환 배포 → 옛 컬럼 삭제"로 두 번에 나눠 배포한다
- 서버 저장소(compose · Caddyfile · ETL 코드)는 새 커밋에 그대로 둔다. ETL 은 헬스 확인 대상이 아니다 —
  ETL 이 깨지면 다음 일일 적재가 FAILED 로 남고 serving 은 직전 상태다. 되돌리려면 `git revert`
- 첫 배포처럼 되돌릴 이미지가 없거나, 이전 이미지도 응답하지 않으면 server 로그를 찍고 멈춘다.
  그때는 [운영](#운영) 표의 *되돌리기*로 손으로 SHA 를 골라 띄운다

## 성능 측정 — 링크를 돌리기 전에만

개발 머신(16 코어)에서 잰 숫자 중 **배수와 메모리 구성은 서버에서도 그대로**지만, ms·req/s 같은 절대값과
포화 지점·버스트·스왑은 이 서버(e2-small, vCPU 2, 2GB)에서 다시 재야 한다. 측정하는 동안 서버
컨테이너를 내리므로 **사용자가 없을 때만** 이 서버에서 잰다. 사용자가 생긴 뒤에는 같은 크기 인스턴스를
따로 띄워서 같은 스크립트를 돌린다.

```bash
cd ~/Where-we-go && git pull          # 측정 코드만 받는다. 서버 이미지는 다시 빌드하지 않는다
tmux new -s perf                      # ssh 가 끊겨도 계속 돈다 (다시 붙기: tmux attach -t perf)
bash deploy/perf/run-on-server.sh --dry-run            # 확인만
bash deploy/perf/run-on-server.sh --pgrouting --twice  # 30분~1시간
```

스크립트가 하는 일: 확인(측정 코드·DB·활성 그래프·ETL 시간) → JDK 25 를 `~/.jdks` 에 받기 →
**서버 컨테이너 내리기** → 측정하는 내내 `vmstat`·DB 메모리 기록 → 알고리즘 대조 · 동시 요청 스윕
(`--twice` 면 연달아 두 번) · pgRouting 대조 → 측정용 표·확장 지우고 **서버 다시 띄우기**(실패해도) →
`perf-results/server-<시각>.tar.gz` 로 묶기. 21:30~23:00 에는 ETL 과 겹쳐서 돌지 않는다.

로컬로 가져오기:

```bash
gcloud compute scp <인스턴스>:~/Where-we-go/perf-results/server-*.tar.gz . --zone <존>
```

읽는 순서:

| 파일 | 볼 것 |
|---|---|
| `summary.md` | **steal 평균·최대** — 공유 코어가 CPU 를 덜 준 몫. **스왑이 돌았는지** — 돌았으면 그 구간 숫자는 메모리 압박이 섞였다 |
| `concurrency.md` | 처리량이 몇에서 멈추나 — 코어가 2 개라 **2** 근처일 것이다. 동시 1 의 탐색 시간 |
| `concurrency-2.md` | 1회차와의 차이 — 오래 달린 뒤 버스트가 줄어든 크기 |
| `pgrouting.md` + `dbmem.log` | 개발 머신에서 못 잰 **DB 쪽 메모리**. pgRouting 단계 시각에 DB 메모리가 얼마나 튀나 |

끝나면 `docker compose ps` 로 server 가 떠 있는지 본다.

첫 측정 결과(2026-11-11, `--twice`)는 [perf-server.md](perf-server.md) 에 정리했다.

## 공개 서버에서 달라지는 것

| | 로컬 | 서버 (`docker-compose.prod.yml`) |
|---|---|---|
| DB 포트 | `127.0.0.1:5432` | 같음 — 밖에서 닿지 않는다 |
| 서버 포트 | `8080` | 닫힘. Caddy 443 으로만 |
| 로그인 쿠키 | http 허용 | **HTTPS 전용** (`WWG_COOKIE_SECURE`) |
| 횟수 제한 | 꺼짐 | **켜짐** (`WWG_RATE_LIMIT`) — IP 당 가입 5/시간 · 로그인 20/10분 · 방 만들기 30/시간 · 행렬 60/10분 |
| 접속자 IP | 그대로 | Caddy 가 붙인 `X-Forwarded-For` 를 믿는다 (서버 포트가 닫혀 있어 Caddy 만 붙일 수 있다) |
