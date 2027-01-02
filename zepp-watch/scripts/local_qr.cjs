/**
 * Zepp 계정 로그인 및 외부 클라우드 업로드 없이(PSK 유출 0%)
 * 정식 BuildMode.PREVIEW 패키지를 빌드해 로컬 Wi-Fi(zpkd1://) QR로 서빙하는 스크립트
 */
const fs = require('fs')
const path = require('path')
const os = require('os')

const appUtilsPath = path.join(
  __dirname,
  '..',
  'node_modules',
  '@zeppos',
  'zeus-cli',
  'private-modules',
  'zeppos-app-utils'
)
const qrPath = require.resolve('qrcode-terminal', {
  paths: [path.join(__dirname, '..', 'node_modules', '@zeppos', 'zeus-cli')]
})
const appUtils = require(appUtilsPath)
const qrcode = require(qrPath)

function pickLanIp() {
  const nets = os.networkInterfaces()
  const candidates = []
  for (const name of Object.keys(nets)) {
    for (const net of nets[name] || []) {
      if (net.family === 'IPv4' && !net.internal) {
        candidates.push(net.address)
      }
    }
  }
  // 192.168.0.x 등 실제 공유기 대역 우선 선택 (WSL/Hyper-V 가상 어댑터 제외)
  const preferred =
    candidates.find((ip) => ip.startsWith('192.168.0.') || ip.startsWith('192.168.1.')) ||
    candidates.find((ip) => ip.startsWith('192.168.')) ||
    candidates.find((ip) => ip.startsWith('10.'))
  return preferred || candidates[0] || '127.0.0.1'
}

async function main() {
  const rootDir = path.resolve(__dirname, '..')
  const secretsPath = path.join(rootDir, 'utils', 'secrets.js')
  if (!fs.existsSync(secretsPath)) {
    console.error('[오류] utils/secrets.js 파일이 없습니다. 먼저 sync_psk.ps1을 실행해주세요.')
    process.exit(1)
  }

  const appJson = JSON.parse(fs.readFileSync(path.join(rootDir, 'app.json'), 'utf8'))
  const bip6Sources = [9765120, 9765121, 10158337]

  console.log('[1/2] Amazfit Bip 6 프리뷰 전용(BuildMode.PREVIEW) 패키지 빌드 중...')
  const { buildSupportV3Config, previewBuild, BuildMode } = appUtils.modules

  const zabFileName = await buildSupportV3Config(rootDir, BuildMode.PREVIEW, {
    sources: bip6Sources,
    renameWithAppId: appJson.app.appId,
    js2bin: false
  })

  if (!zabFileName) {
    throw new Error('프리뷰 패키지 빌드에 실패했습니다.')
  }

  const hostArg = process.argv.find((a) => a.startsWith('--host='))
  const lanIp = hostArg ? hostArg.split('=')[1] : pickLanIp()

  const previewRes = await previewBuild(
    rootDir,
    { local: true, host: lanIp },
    `./dist/${zabFileName}`,
    appJson.app.appType,
    'preview'
  )

  console.log('\n[2/2] 프리뷰 패키지 준비 완료! Zepp 앱 -> 프로필 -> Amazfit Bip 6 -> 개발자 모드 -> 미니 프로그램 -> [스캔]으로 찍으세요:\n')
  qrcode.generate(previewRes.url, { small: true })
  console.log(`\n로컬 프리뷰 주소: ${previewRes.url}`)
  console.log('(정식 Preview 모드 패키지 · 설치 완료 후 Ctrl+C로 종료하세요)')

  const shutdown = async () => {
    if (previewRes && previewRes.close) {
      await previewRes.close()
    }
    process.exit(0)
  }
  process.once('SIGINT', shutdown)
  process.once('SIGTERM', shutdown)
}

main().catch((err) => {
  console.error(err)
  process.exit(1)
})
