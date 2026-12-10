package skakapo.agent

import munit.FunSuite

/** Claude: キーの種類で送り方（x-api-key か Bearer か）を選ぶ. */
class ClaudeSpec extends FunSuite {

  test("Console の API キーは x-api-key で、それ以外は Bearer で送る") {
    assert(Claude.usesApiKeyHeader("sk-ant-api03-xxxx"))
    assert(!Claude.usesApiKeyHeader("sk-ant-svc-xxxx"))
    assert(!Claude.usesApiKeyHeader("sk-ant-oat01-xxxx"))
  }
}
