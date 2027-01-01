import crypto from 'node:crypto'
import assert from 'node:assert/strict'
import {
  sha256,
  hmacSha256,
  hexToBytes,
  bytesToHex,
  buildSignedCommand,
  parseChallenge,
  parseStatus,
  CarCmd
} from '../utils/crypto_hmac.js'

// 1. RFC 4231 Test Case 2 검증
{
  const key = new TextEncoder().encode('Jefe')
  const data = new TextEncoder().encode('what do ya want for nothing?')
  const got = bytesToHex(hmacSha256(key, data))
  const expected = '5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843'
  assert.equal(got, expected, 'RFC 4231 Test Case 2 불일치')
}

// 2. Node crypto와 500회 랜덤 퍼징 대조 (buildSignedCommand 바이트 단위 100% 검증)
for (let i = 0; i < 500; i++) {
  const psk = crypto.randomBytes(32)
  const nonce = crypto.randomBytes(16)
  const cmd = [CarCmd.UNLOCK, CarCmd.LOCK, CarCmd.REMOTE_START, CarCmd.KEY_POWER_ON][i % 4]
  const counter = (i === 0 ? 1 : crypto.randomInt(0, 0xffffffff)) >>> 0

  const gotPacket = buildSignedCommand(psk, nonce, cmd, counter)
  assert.equal(gotPacket.length, 21)

  const cntBuf = Buffer.alloc(4)
  cntBuf.writeUInt32LE(counter, 0)
  const authMsg = Buffer.concat([psk.subarray(0, 0), nonce, Buffer.from([cmd]), cntBuf])
  const expectedMac = crypto.createHmac('sha256', psk).update(authMsg).digest()
  const expectedPacket = Buffer.concat([Buffer.from([cmd]), cntBuf, expectedMac.subarray(0, 16)])

  assert.equal(bytesToHex(gotPacket), expectedPacket.toString('hex'), `퍼징 #${i} 패킷 불일치`)
}

// 3. Challenge / Status 파서 검증
{
  const rawCh = new Uint8Array(20)
  for (let i = 0; i < 16; i++) rawCh[i] = i + 1
  const dv = new DataView(rawCh.buffer)
  dv.setUint32(16, 0x89abcdef, true)
  const parsed = parseChallenge(rawCh.buffer)
  assert.equal(parsed.nextCounter, 0x89abcdef)
  assert.equal(parsed.nonce[0], 1)
  assert.equal(parsed.nonce[15], 16)

  const rawSt = new Uint8Array([1, 1, 0xe4, 0x0c, 0xb5, 0x01, 0x00, 0x01]) // 3300mV, -75dBm
  const st = parseStatus(rawSt.buffer)
  assert.equal(st.state, 1)
  assert.equal(st.keyPowerOn, true)
  assert.equal(st.batteryMv, 3300)
  assert.equal(st.rssiAvg, -75)
  assert.equal(st.lastCmd, 1)
  assert.equal(st.lastResult, 0)
}

console.log('CRYPTO_VERIFY_OK: SHA-256 / HMAC-SHA256 / 21B SignedCommand 500회 교차 검증 100% 통과')
