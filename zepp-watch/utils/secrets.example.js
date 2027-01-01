/**
 * 공개 저장소용 예시 PSK 파일입니다.
 * 실제 빌드 전 `powershell -ExecutionPolicy Bypass -File .\scripts\sync_psk.ps1`를 실행하면
 * android/local.properties의 carnokey.pskHex 값을 읽어 로컬 전용 `utils/secrets.js`(Git 제외)가 생성됩니다.
 */
export const CARNOKEY_PSK_HEX = '000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f'
