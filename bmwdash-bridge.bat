@echo off
title bmwdash bridge
rem Starts the Wi-Fi bridge for the bmwdash dashboard. Keep this window open while you use the dashboard.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0bmwdash-bridge.ps1" %*
pause
