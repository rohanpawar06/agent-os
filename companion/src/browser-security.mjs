import { lookup } from "node:dns/promises";
import { isIP } from "node:net";

const dnsCache = new Map();

export function isPrivateAddress(address) {
  const type = isIP(address);
  if (type === 4) {
    const octets = address.split(".").map(Number);
    const [a, b] = octets;
    const c = octets[2];
    return a === 0 || a === 10 || a === 127 || (a === 100 && b >= 64 && b <= 127)
      || (a === 169 && b === 254) || (a === 172 && b >= 16 && b <= 31)
      || (a === 192 && (b === 0 || b === 168 || (b === 88 && c === 99)))
      || (a === 198 && (b === 18 || b === 19 || (b === 51 && c === 100)))
      || (a === 203 && b === 0 && c === 113) || a >= 224;
  }
  if (type === 6) {
    const words = expandIpv6(address);
    if (!words) return true;
    const value = words.reduce((total, word) => (total << 16n) | BigInt(word), 0n);
    const topThreeBits = value >> 125n;
    const first32 = value >> 96n;
    return topThreeBits !== 1n || first32 === 0x20010db8n || first32 === 0x20010000n
      || (value >> 112n) === 0x2002n;
  }
  return true;
}

function expandIpv6(address) {
  let text = address.toLowerCase();
  if (text.includes(".")) {
    const ipv4 = text.slice(text.lastIndexOf(":") + 1).split(".").map(Number);
    if (ipv4.length !== 4 || ipv4.some((part) => !Number.isInteger(part) || part < 0 || part > 255)) return null;
    const high = ((ipv4[0] << 8) | ipv4[1]).toString(16);
    const low = ((ipv4[2] << 8) | ipv4[3]).toString(16);
    text = text.slice(0, text.lastIndexOf(":")) + ":" + high + ":" + low;
  }
  const halves = text.split("::");
  if (halves.length > 2) return null;
  const left = halves[0] ? halves[0].split(":") : [];
  const right = halves.length === 2 && halves[1] ? halves[1].split(":") : [];
  const fillCount = 8 - left.length - right.length;
  if ((halves.length === 1 && fillCount !== 0) || (halves.length === 2 && fillCount < 1)) return null;
  const words = [...left, ...Array(fillCount).fill("0"), ...right];
  if (words.length !== 8 || words.some((word) => !/^[0-9a-f]{1,4}$/.test(word))) return null;
  return words.map((word) => Number.parseInt(word, 16));
}

export async function isPublicHostAllowed(host, allowedHosts, resolver = lookup) {
  if (!allowedHosts.includes(host)) return false;
  const cached = dnsCache.get(host);
  if (cached && Date.now() < cached.expiresAt) return cached.allowed;
  try {
    const addresses = await resolver(host, { all: true, verbatim: true });
    const allowed = addresses.length > 0 && addresses.every(({ address }) => !isPrivateAddress(address));
    dnsCache.set(host, { allowed, expiresAt: Date.now() + 30_000 });
    return allowed;
  } catch {
    dnsCache.set(host, { allowed: false, expiresAt: Date.now() + 10_000 });
    return false;
  }
}
