import assert from "node:assert/strict";
import test from "node:test";
import { buildHostResolverRules, isPrivateAddress, isPublicHostAllowed } from "../src/browser-security.mjs";

test("blocks loopback, private, link-local, reserved, and multicast IP addresses", () => {
  for (const address of [
    "0.1.2.3", "10.1.2.3", "100.64.0.1", "127.0.0.1", "169.254.1.1", "172.31.255.255",
    "192.0.2.1", "192.168.1.1", "198.18.0.1", "198.51.100.5", "203.0.113.5", "224.0.0.1",
    "::", "::1", "::ffff:127.0.0.1", "fc00::1", "fd12::1", "fe80::1", "ff02::1",
    "2001:db8::1", "2001:0::1", "2001:2::1", "2001:20::1", "2002::1", "3fff::1",
  ]) assert.equal(isPrivateAddress(address), true, `${address} should be blocked`);
});

test("allows ordinary globally routable IPv4 and IPv6 addresses", () => {
  for (const address of ["1.1.1.1", "93.184.216.34", "2606:4700:4700::1111", "2001:4860:4860::8888"]) {
    assert.equal(isPrivateAddress(address), false, `${address} should be allowed`);
  }
});

test("requires exact host approval and rejects DNS results that include any private address", async () => {
  let resolverCalls = 0;
  const resolver = async () => {
    resolverCalls++;
    return [{ address: "93.184.216.34", family: 4 }];
  };
  assert.equal(await isPublicHostAllowed("other.example.com", ["docs.example.com"], resolver), false);
  assert.equal(resolverCalls, 0);
  assert.equal(await isPublicHostAllowed("docs.example.com", ["docs.example.com"], resolver), true);

  const mixedResolver = async () => [
    { address: "93.184.216.34", family: 4 },
    { address: "10.1.2.3", family: 4 },
  ];
  assert.equal(await isPublicHostAllowed("mixed.example.net", ["mixed.example.net"], mixedResolver), false);
});

test("pins approved browser hostnames to the public IP addresses that passed validation", async () => {
  const resolver = async () => [
    { address: "93.184.216.34", family: 4 },
    { address: "2606:4700:4700::1111", family: 6 },
  ];
  assert.equal(await buildHostResolverRules(["pinned.example.org"], resolver), "MAP pinned.example.org 93.184.216.34");

  const privateResolver = async () => [{ address: "192.168.1.10", family: 4 }];
  await assert.rejects(buildHostResolverRules(["private.example.org"], privateResolver), /did not resolve exclusively to public addresses/);
});
