import { describe, expect, it } from "vitest"

import { parseSnapshotEnvelope } from "../electron/convexRead.ts"

describe("Linux remote read transport", () => {
  it.each(["READ_TOKEN_INVALID", "DEVICE_UNAUTHORIZED"])(
    "classifies structured %s as unauthorized",
    (code) => {
      expect(parseSnapshotEnvelope({
        httpStatus: 200,
        body: JSON.stringify({
          status: "error",
          errorData: { code, message: "redacted" },
        }),
      }, "2026-12-15T00:00:00.000Z", true)).toEqual({ status: "unauthorized" })
    },
  )

  it("also classifies JSON-encoded structured error data", () => {
    expect(parseSnapshotEnvelope({
      httpStatus: 200,
      body: JSON.stringify({
        status: "error",
        errorData: JSON.stringify({ code: "READ_TOKEN_INVALID", message: "redacted" }),
      }),
    }, "2026-12-15T00:00:00.000Z", true)).toEqual({ status: "unauthorized" })
  })
})
