@echo off
rem Dubbelklik: start het hulpje op elke gekoppelde gsm waar het niet meer draait.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0hulpje.ps1" %*
