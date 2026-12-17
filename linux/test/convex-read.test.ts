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

  const snapshotFor = (errorData: unknown, errorMessage?: string) => parseSnapshotEnvelope({
    httpStatus: 200,
    body: JSON.stringify({ status: "error", errorData, ...(errorMessage === undefined ? {} : { errorMessage }) }),
  }, "2026-12-15T00:00:00.000Z", true)

  it.each([
    { code: "VALIDATION_FAILED", message: "Unauthorized: invalid read token" },
    { code: "CONFIG_MISSING", message: "read auth is not configured (fail-closed)." },
    { code: "READ_FORBIDDEN", message: "Unauthorized" },
  ])("does not classify structured $code as unauthorized whatever its text says", (errorData) => {
    expect(snapshotFor(errorData).status).toBe("unavailable")
    expect(snapshotFor(JSON.stringify(errorData)).status).toBe("unavailable")
    expect(snapshotFor(errorData, "Unauthorized: invalid read token").status).toBe("unavailable")
  })

  it("keeps the legacy plain-string unauthorized fallback only when no structured code exists", () => {
    expect(snapshotFor("Unauthorized: invalid read token")).toEqual({ status: "unauthorized" })
    expect(snapshotFor("read auth is not configured (fail-closed).").status).toBe("unavailable")
    expect(snapshotFor({ message: "read auth is not configured" }).status).toBe("unavailable")
  })
})
