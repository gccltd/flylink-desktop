import Foundation
import CryptoKit

/// Cognito SRP (USER_SRP_AUTH) ported 1:1 from Windows
/// AccountSync.cs (itself a port of CognitoAuth.kt): same pool,
/// same padHex rules, same HKDF "Caldera Derived Key".
/// Swift has no bignum, so the 3072-bit modpow runs on a small
/// Montgomery-multiplication implementation below; correctness
/// is pinned by SRP.selfTest() known-answer vectors (K value
/// from Windows/Kotlin + a fixed signature vector).
enum SRP {
    static let poolName = "k52Oj4Qhc"
    static let mainClientId = "bdajqt4ifjkb5cfmlsn9emtv4"
    static let bootstrapClientId = "2tpmd7u9phuh5bgddibtumeaps"
    static let cognitoEndpoint = "https://cognito-idp.ap-northeast-1.amazonaws.com/"

    private static let nHex =
        "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1" +
        "29024E088A67CC74020BBEA63B139B22514A08798E3404DD" +
        "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245" +
        "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
        "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3D" +
        "C2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F" +
        "83655D23DCA3AD961C62F356208552BB9ED529077096966D" +
        "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
        "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9" +
        "DE2BCBF6955817183995497CEA956AE515D2261898FA0510" +
        "15728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64" +
        "ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7" +
        "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6B" +
        "F12FFA06D98A0864D87602733EC86A64521F2B18177B200C" +
        "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB31" +
        "43DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF"
    static var bigN: BigUInt { BigUInt(hex: nHex) }
    /// K = H(00 || N padded to 768 hex || 02). Trimming the
    /// leading zero is load-bearing (Windows 2026-12-24 bug).
    static var k: BigUInt {
        BigUInt(hex: hexHash("00" + String(repeating: "0", count: max(0, 768 - nHex.count))
                              + nHex.lowercased() + "02"))
    }

    static func clientKey() -> (smallA: BigUInt, largeA: BigUInt) {
        var rng = SystemRandomNumberGenerator()
        let bytes = (0..<128).map { _ in UInt8.random(in: 0...255, using: &rng) }
        let smallA = BigUInt(bytesBE: bytes).mod(bigN)
        return (smallA, BigUInt(2).modPow(smallA, bigN))
    }

    static func signature(userId: String, password: String,
                          smallA: BigUInt, largeA: BigUInt,
                          serverBHex: String, saltHex: String,
                          secretBlockBase64: String,
                          timestamp: String) -> String? {
        let n = bigN
        let serverB = BigUInt(hex: serverBHex)
        if serverB.mod(n).isZero { return nil }
        let u = BigUInt(hex: hexHash(padHex(largeA) + padHex(serverB)))
        if u.isZero { return nil }
        let userPassHash = sha256Hex(Data("\(poolName)\(userId):\(password)".utf8))
        let x = BigUInt(hex: hexHash(padHex(saltHex) + userPassHash))
        let gx = BigUInt(2).modPow(x, n)
        let base = serverB.subMod(k.modMul(gx, n), n)
        let s = base.modPow(smallA + u * x, n)
        let derived = hkdf(ikm: hexToBytes(padHex(s)), salt: hexToBytes(padHex(u)))
        guard let secretBlock = Data(base64Encoded: secretBlockBase64) else { return nil }
        var message = Data(poolName.utf8)
        message += Data(userId.utf8); message += secretBlock
        message += Data(timestamp.utf8)
        let mac = HMAC<SHA256>.authenticationCode(
            for: message, using: SymmetricKey(data: derived))
        return Data(mac).base64EncodedString()
    }

    // Windows PadHex parity: server SALT keeps leading 00 bytes.
    static func padHex(_ v: BigUInt) -> String { padHex(v.hexString) }
    static func padHex(_ hex: String) -> String {
        var r = hex.lowercased()
        if r.isEmpty { r = "00" }
        if r.count % 2 == 1 { r = "0" + r }
        else if "89abcdef".contains(r.first!) { r = "00" + r }
        return r
    }
    static func hexToBytes(_ hex: String) -> Data {
        let clean = hex.count % 2 == 1 ? "0" + hex : hex
        var out = Data(); out.reserveCapacity(clean.count / 2)
        var i = clean.startIndex
        while i < clean.endIndex {
            let j = clean.index(i, offsetBy: 2)
            out.append(UInt8(clean[i..<j], radix: 16) ?? 0)
            i = j
        }
        return out
    }
    static func sha256Hex(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }
    static func hexHash(_ hex: String) -> String { sha256Hex(hexToBytes(hex)) }
    private static func hkdf(ikm: Data, salt: Data) -> Data {
        let prk = HMAC<SHA256>.authenticationCode(
            for: ikm, using: SymmetricKey(data: salt))
        var info = Data("Caldera Derived Key".utf8); info.append(1)
        let okm = HMAC<SHA256>.authenticationCode(
            for: info, using: SymmetricKey(data: Data(prk)))
        return Data(okm).prefix(16)
    }

    /// Offline known-answer check: K, padHex, largeA and the
    /// full signature for fixed inputs (vector computed
    /// independently with Python bigints). No network.
    static func selfTest() -> Bool {
        if k.hexString != "538282c4354742d7cbbde2359fcf67f9f5b3a6b08791e5011b43b8a5b66d9ee6" {
            return false
        }
        if padHex("007f") != "007f" || padHex("ff") != "00ff" { return false }
        let smallA = BigUInt(hex: String(repeating: "1234567890abcdef", count: 8))
        let largeA = BigUInt(2).modPow(smallA, bigN)
        if !largeA.hexString.hasPrefix("43d2d516d47d976a") ||
            !largeA.hexString.hasSuffix("5697f0648f44fec144af69bff0f0d6f72a4") {
            return false
        }
        let sig = signature(
            userId: "fixture-user-id", password: "fixture-password",
            smallA: smallA, largeA: largeA,
            serverBHex: String(repeating: "fedcba0987654321", count: 16),
            saltHex: "00a1b2c3d4e5f60718293a4b5c6d7e8f",
            secretBlockBase64: Data("fixture-secret-block-0123456789".utf8)
                .base64EncodedString(),
            timestamp: "Thu Jan 1 00:00:00 UTC 2026")
        return sig == "uwTu/Q2Q4hSKyRMIb8mH1ba7YYqguDbmFc73ZPVkpjo="
    }
}

/// Minimal unsigned bignum: little-endian UInt64 limbs,
/// Montgomery modular multiplication/power (modulus odd).
struct BigUInt: Equatable {
    private(set) var limbs: [UInt64] // normalized, no trailing zeros; [] == 0
    init(limbs: [UInt64]) {
        var l = limbs
        while l.last == 0 { l.removeLast() }
        self.limbs = l
    }
    init(_ v: UInt64) { self.init(limbs: v == 0 ? [] : [v]) }
    init(hex: String) {
        var h = hex.lowercased().filter { $0.isHexDigit }
        if h.count % 2 == 1 { h = "0" + h }
        self.init(bytesBE: [UInt8](SRP.hexToBytes(h)))
    }
    init(bytesBE bytes: [UInt8]) {
        var l: [UInt64] = []
        var i = bytes.count
        while i > 0 {
            var limb: UInt64 = 0
            let start = max(0, i - 8)
            for b in bytes[start..<i] { limb = (limb << 8) | UInt64(b) }
            l.append(limb); i = start
        }
        self.init(limbs: l)
    }
    var isZero: Bool { limbs.isEmpty }
    var hexString: String {
        guard let top = limbs.last else { return "0" }
        var s = String(top, radix: 16)
        for limb in limbs.dropLast().reversed() {
            s += String(format: "%016llx", limb)
        }
        return s
    }
    static func compare(_ a: BigUInt, _ b: BigUInt) -> Int {
        if a.limbs.count != b.limbs.count {
            return a.limbs.count < b.limbs.count ? -1 : 1
        }
        for i in (0..<a.limbs.count).reversed() where a.limbs[i] != b.limbs[i] {
            return a.limbs[i] < b.limbs[i] ? -1 : 1
        }
        return 0
    }
    static func + (a: BigUInt, b: BigUInt) -> BigUInt {
        var out: [UInt64] = []; var carry: UInt64 = 0
        for i in 0..<max(a.limbs.count, b.limbs.count) {
            let x = i < a.limbs.count ? a.limbs[i] : 0
            let y = i < b.limbs.count ? b.limbs[i] : 0
            let (s1, o1) = x.addingReportingOverflow(y)
            let (s2, o2) = s1.addingReportingOverflow(carry)
            out.append(s2); carry = (o1 || o2) ? 1 : 0
        }
        if carry > 0 { out.append(carry) }
        return BigUInt(limbs: out)
    }
    /// Requires a >= b.
    static func - (a: BigUInt, b: BigUInt) -> BigUInt {
        var out: [UInt64] = []; var borrow: UInt64 = 0
        for i in 0..<a.limbs.count {
            let y = i < b.limbs.count ? b.limbs[i] : 0
            let (d1, o1) = a.limbs[i].subtractingReportingOverflow(y)
            let (d2, o2) = d1.subtractingReportingOverflow(borrow)
            out.append(d2); borrow = (o1 || o2) ? 1 : 0
        }
        return BigUInt(limbs: out)
    }
    static func * (a: BigUInt, b: BigUInt) -> BigUInt {
        if a.isZero || b.isZero { return BigUInt(0) }
        var out = [UInt64](repeating: 0, count: a.limbs.count + b.limbs.count)
        for i in 0..<a.limbs.count {
            var carry: UInt64 = 0
            for j in 0..<b.limbs.count {
                let p = a.limbs[i].multipliedFullWidth(by: b.limbs[j])
                let (s1, o1) = out[i + j].addingReportingOverflow(p.low)
                let (s2, o2) = s1.addingReportingOverflow(carry)
                out[i + j] = s2
                carry = p.high &+ (o1 ? 1 : 0) &+ (o2 ? 1 : 0)
            }
            out[i + b.limbs.count] = carry
        }
        return BigUInt(limbs: out)
    }
    func subMod(_ other: BigUInt, _ m: BigUInt) -> BigUInt {
        let a = mod(m), b = other.mod(m)
        return BigUInt.compare(a, b) >= 0 ? a - b : a + m - b
    }
    /// Remainder via binary long division (only used for
    /// small reductions: client key, serverB check, operands
    /// already near modulus size).
    func mod(_ m: BigUInt) -> BigUInt {
        if BigUInt.compare(self, m) < 0 { return self }
        var rem = BigUInt(0)
        let totalBits = limbs.count * 64
        for bit in (0..<totalBits).reversed() {
            rem = rem.shiftedLeft1()
            if (limbs[bit / 64] >> UInt64(bit % 64)) & 1 == 1 {
                if rem.limbs.isEmpty { rem.limbs = [1] } else { rem.limbs[0] |= 1 }
            }
            if BigUInt.compare(rem, m) >= 0 { rem = rem - m }
        }
        return rem
    }
    private func shiftedLeft1() -> BigUInt {
        if isZero { return self }
        var out: [UInt64] = []; var carry: UInt64 = 0
        for limb in limbs {
            out.append((limb << 1) | carry); carry = limb >> 63
        }
        if carry > 0 { out.append(carry) }
        return BigUInt(limbs: out)
    }
    func modMul(_ other: BigUInt, _ m: BigUInt) -> BigUInt {
        let ctx = Montgomery(m)
        return ctx.fromMont(ctx.mul(ctx.toMont(mod(m)), ctx.toMont(other.mod(m))))
    }
    func modPow(_ exp: BigUInt, _ m: BigUInt) -> BigUInt {
        let ctx = Montgomery(m)
        var result = ctx.toMont(BigUInt(1))
        var base = ctx.toMont(mod(m))
        let bits = exp.limbs.count * 64
        for bit in 0..<bits {
            if (exp.limbs[bit / 64] >> UInt64(bit % 64)) & 1 == 1 {
                result = ctx.mul(result, base)
            }
            if bit + 1 < bits { base = ctx.mul(base, base) }
        }
        return ctx.fromMont(result)
    }
}

/// Montgomery reduction for an odd modulus (CIOS).
private struct Montgomery {
    let m: BigUInt
    let s: Int           // limb count of modulus
    let mPrime: UInt64   // -m^-1 mod 2^64
    let r2: BigUInt      // R^2 mod m, R = 2^(64s)
    init(_ m: BigUInt) {
        self.m = m; self.s = m.limbs.count
        var inv: UInt64 = 1
        for _ in 0..<6 { inv = inv &* (2 &- m.limbs[0] &* inv) }
        self.mPrime = 0 &- inv
        // R^2 mod m by repeated doubling
        var r = BigUInt(1)
        for _ in 0..<(128 * s) {
            r = r + r
            if BigUInt.compare(r, m) >= 0 { r = r - m }
        }
        self.r2 = r
    }
    private func padded(_ a: BigUInt) -> [UInt64] {
        a.limbs + [UInt64](repeating: 0, count: max(0, s - a.limbs.count))
    }
    func toMont(_ a: BigUInt) -> BigUInt { mul(a, r2) }
    func fromMont(_ a: BigUInt) -> BigUInt { mul(a, BigUInt(1)) }
    func mul(_ a: BigUInt, _ b: BigUInt) -> BigUInt {
        let x = padded(a), y = padded(b)
        var t = [UInt64](repeating: 0, count: s + 2)
        for i in 0..<s {
            var carry: UInt64 = 0
            for j in 0..<s {
                let p = x[j].multipliedFullWidth(by: y[i])
                let (s1, o1) = t[j].addingReportingOverflow(p.low)
                let (s2, o2) = s1.addingReportingOverflow(carry)
                t[j] = s2
                carry = p.high &+ (o1 ? 1 : 0) &+ (o2 ? 1 : 0)
            }
            let (s1, o1) = t[s].addingReportingOverflow(carry)
            t[s] = s1; t[s + 1] = o1 ? 1 : 0
            // reduction step
            let q = t[0] &* mPrime
            carry = 0
            for j in 0..<s {
                let p = q.multipliedFullWidth(by: m.limbs[j])
                let (u1, o1) = t[j].addingReportingOverflow(p.low)
                let (u2, o2) = u1.addingReportingOverflow(carry)
                t[j] = u2
                carry = p.high &+ (o1 ? 1 : 0) &+ (o2 ? 1 : 0)
            }
            let (u1, o3) = t[s].addingReportingOverflow(carry)
            t[s] = u1; t[s + 1] = t[s + 1] &+ (o3 ? 1 : 0)
            // shift right one limb
            for j in 0...s { t[j] = t[j + 1] }
            t[s + 1] = 0
        }
        var result = BigUInt(limbs: Array(t[0..<s]))
        if t[s] > 0 || BigUInt.compare(result, m) >= 0 {
            // result < 2m by construction when inputs < m
            result = BigUInt(limbs: Array(t[0...s])) - m
        }
        return result
    }
}
