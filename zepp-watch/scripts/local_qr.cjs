/**
 * Zepp 계정 로그인 및 외부 클라우드 업로드 없이(PSK 유출 0%)
 * 로컬 Wi-Fi(zpkd1://) QR 코드로 Amazfit Bip 6 시계에 즉시 설치하는 서버
 */
const fs = require('fs')
const path = require('path')
const http = require('http')
const os = require('os')
const { execSync } = require('child_process')

const jszipPath = require.resolve('jszip', {
  paths: [path.join(__dirname, '..', 'node_modules', '@zeppos', 'zeus-cli')]
})
const qrPath = require.resolve('qrcode-terminal', {
  paths: [path.join(__dirname, '..', 'node_modules', '@zeppos', 'zeus-cli')]
})
const JSZip = require(jszipPath)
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
  const preferred = candidates.find((ip) => ip.startsWith('192.168.') || ip.startsWith('10.'))
  return preferred || candidates[0] || '127.0.0.1'
}

async function main() {
  const rootDir = path.resolve(__dirname, '..')
  const secretsPath = path.join(rootDir, 'utils', 'secrets.js')
  if (!fs.existsSync(secretsPath)) {
    console.error('[오류] utils/secrets.js 파일이 없습니다. 먼저 sync_psk.ps1을 실행해주세요.')
    process.exit(1)
  }

  console.log('[1/2] Amazfit Bip 6 워치 패키지 로컬 빌드 중...')
  execSync('npx zeus build', { cwd: rootDir, stdio: 'inherit' })

  const distDir = path.join(rootDir, 'dist')
  const zabFiles = fs
    .readdirSync(distDir)
    .filter((f) => f.endsWith('.zab'))
    .map((f) => ({ name: f, mtime: fs.statSync(path.join(distDir, f)).mtimeMs }))
    .sort((a, b) => b.mtime - a.mtime)

  if (!zabFiles.length) {
    throw new Error('dist 폴더에서 .zab 빌드 산출물을 찾을 수 없습니다.')
  }

  const zabFull = path.join(distDir, zabFiles[0].name)
  const zabZip = await JSZip.loadAsync(fs.readFileSync(zabFull))
  const zpkNames = Object.keys(zabZip.files).filter((f) => !f.endsWith('/') && f.endsWith('.zpk'))
  if (!zpkNames.length) {
    throw new Error('.zab 내부에 .zpk 패키지가 없습니다.')
  }

  const zpkBuffer = await zabZip.file(zpkNames[0]).async('nodebuffer')
  const urlPath = '/dist/carnokey-bip6.zip'

  const server = http.createServer((req, res) => {
    const reqPath = (req.url || '').split('?')[0]
    if (req.method === 'GET' && reqPath === urlPath) {
      console.log(`[다운로드] 스마트폰 Zepp 앱에서 워치 패키지를 가져가는 중... (${zpkBuffer.length} bytes)`)
      res.writeHead(200, {
        'Content-Type': 'application/zip',
        'Content-Length': zpkBuffer.length
      })
      res.end(zpkBuffer)
    } else {
      res.writeHead(404)
      res.end('Not Found')
    }
  })

  const hostArg = process.argv.find((a) => a.startsWith('--host='))
  const lanIp = hostArg ? hostArg.split('=')[1] : pickLanIp()

  server.listen(0, '0.0.0.0', () => {
    const port = server.address().port
    const zpkUrl = `zpkd1://${lanIp}:${port}${urlPath}`
    console.log('\n[2/2] 준비 완료! 스마트폰 Zepp 앱 -> 프로필 -> Amazfit Bip 6 -> 개발자 모드 -> 미니 프로그램 -> [스캔]으로 아래 QR을 찍으세요:\n')
    qrcode.generate(zpkUrl, { small: true })
    console.log(`\n로컬 전송 주소: ${zpkUrl}`)
    console.log('(외부 클라우드 업로드 없음 · 설치 완료 후 Ctrl+C로 종료하세요)')
  })
}

main().catch((err) => {
  console.error(err)
  process.exit(1)
})
