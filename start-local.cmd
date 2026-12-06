@echo off
setlocal
cd /d "%~dp0"
set "ORCHESTRA_COMPOSE_ENV_FILE="
if exist ".local\compose.env" (
    set "ORCHESTRA_COMPOSE_ENV_FILE=--env-file .local/compose.env"
) else (
    if not defined ORCHESTRA_API_PORT set "ORCHESTRA_API_PORT=8176"
    if not defined ORCHESTRA_DB_PORT set "ORCHESTRA_DB_PORT=55436"
)
docker compose version >nul
if errorlevel 1 (
    echo Docker Compose is unavailable. Start Docker Desktop and retry.
    exit /b 1
)
set "FABRIC_PROVIDER_FILE="
if exist ".local\deepseek.key" set "FABRIC_PROVIDER_FILE=-f infra/compose.deepseek.yaml"
set "FABRIC_TRAFFIC_FILE="
if exist ".local\amap.key" set "FABRIC_TRAFFIC_FILE=-f infra/compose.amap.yaml"
set "ORCHESTRA_COMPOSE_FILES=%ORCHESTRA_COMPOSE_ENV_FILE% -f infra/compose.yaml %FABRIC_PROVIDER_FILE% %FABRIC_TRAFFIC_FILE%"
docker compose %ORCHESTRA_COMPOSE_FILES% build api
if errorlevel 1 exit /b 1
docker compose %ORCHESTRA_COMPOSE_FILES% build web
if errorlevel 1 exit /b 1
docker compose %ORCHESTRA_COMPOSE_FILES% up -d --no-build --wait --wait-timeout 120
if errorlevel 1 exit /b 1
for /f %%a in ('docker compose %ORCHESTRA_COMPOSE_FILES% port web 8080') do echo Web: http://%%a/
for /f %%a in ('docker compose %ORCHESTRA_COMPOSE_FILES% port api 8174') do echo API: http://%%a/docs
