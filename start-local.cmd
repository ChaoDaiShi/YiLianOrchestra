@echo off
setlocal
cd /d "%~dp0"
if not defined ORCHESTRA_API_PORT set "ORCHESTRA_API_PORT=8176"
if not defined ORCHESTRA_DB_PORT set "ORCHESTRA_DB_PORT=55436"
if not defined ORCHESTRA_WEB_PORT set "ORCHESTRA_WEB_PORT=8184"
docker compose version >nul
if errorlevel 1 (
    echo Docker Compose is unavailable. Start Docker Desktop and retry.
    exit /b 1
)
set "FABRIC_PROVIDER_FILE="
if exist ".local\deepseek.key" set "FABRIC_PROVIDER_FILE=-f infra/compose.deepseek.yaml"
set "FABRIC_TRAFFIC_FILE="
if exist ".local\amap.key" set "FABRIC_TRAFFIC_FILE=-f infra/compose.amap.yaml"
docker compose -f infra/compose.yaml %FABRIC_PROVIDER_FILE% %FABRIC_TRAFFIC_FILE% up -d --build --wait --wait-timeout 120
if errorlevel 1 exit /b 1
echo Web: http://127.0.0.1:%ORCHESTRA_WEB_PORT%/
echo API: http://127.0.0.1:%ORCHESTRA_API_PORT%/docs
