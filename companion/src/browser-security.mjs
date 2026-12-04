import { lookup } from "node:dns/promises";
import { isIP } from "node:net";

const dnsCache = new Map();
const IPV6_BLOCKED_PREFIXES = [["2001::", 23], ["2001:2::", 48], ["2001:db8::", 32], ["2002::", 16], ["3fff::", 20]];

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
    const value = ipv6Value(address);
    if (value === null) return true;
    const topThreeBits = value >> 125n;
    return topThreeBits !== 1n || IPV6_BLOCKED_PREFIXES.some(([prefix, bits]) => inIpv6Prefix(value, prefix, bits));
  }
  return true;
}

function ipv6Value(address) {
  const words = expandIpv6(address);
  return words ? words.reduce((total, word) => (total << 16n) | BigInt(word), 0n) : null;
}

function inIpv6Prefix(value, prefix, bits) {
  const prefixValue = ipv6Value(prefix);
  if (prefixValue === null) return true;
  const shift = BigInt(128 - bits);
  return (value >> shift) === (prefixValue >> shift);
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

export async function publicAddressesForHost(host, allowedHosts, resolver = lookup) {
  if (!allowedHosts.includes(host)) return [];
  const cached = dnsCache.get(host);
  if (cached && Date.now() < cached.expiresAt) return cached.addresses;
  try {
    const addresses = await resolver(host, { all: true, verbatim: true });
    const publicAddresses = addresses.map(({ address }) => address).filter((address) => !isPrivateAddress(address));
    const safe = addresses.length > 0 && publicAddresses.length === addresses.length;
    const result = safe ? [...new Set(publicAddresses)] : [];
    dnsCache.set(host, { addresses: result, expiresAt: Date.now() + 30_000 });
    return result;
  } catch {
    dnsCache.set(host, { addresses: [], expiresAt: Date.now() + 10_000 });
    return [];
  }
}

export async function isPublicHostAllowed(host, allowedHosts, resolver = lookup) {
  return (await publicAddressesForHost(host, allowedHosts, resolver)).length > 0;
}

export async function buildHostResolverRules(allowedHosts, resolver = lookup) {
  const rules = [];
  for (const host of allowedHosts) {
    const addresses = await publicAddressesForHost(host, allowedHosts, resolver);
    if (!addresses.length) throw new Error(`The browser host '${host}' did not resolve exclusively to public addresses.`);
    const address = addresses.find((item) => isIP(item) === 4) ?? addresses[0];
    const mappedAddress = isIP(address) === 6 ? `[${address}]` : address;
    rules.push(`MAP ${host} ${mappedAddress}`);
  }
  return rules.join(",");
}
