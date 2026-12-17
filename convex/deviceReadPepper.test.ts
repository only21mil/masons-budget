import { describe, expect, it } from "vitest";
import type { FunctionReference } from "convex/server";
import { freshSecret, pairMobileDevice, setDeploymentEnv, testConvex, useIsolatedDeploymentEnv } from "./harness.test-utils";

useIsolatedDeploymentEnv();
const listTransactions = "tables:listTransactions" as unknown as FunctionReference<"query", "public", { viewer: "victor"; deviceId: string; deviceToken: string }, { rows: Array<{ txId: string }> }>;

describe("peppered device reads", () => {
  it("reads with the peppered representation", async () => {
    const t = testConvex();
    const syncToken = freshSecret();
    setDeploymentEnv({ CONVEX_SYNC_TOKEN: syncToken, DEVICE_TOKEN_PEPPER: freshSecret() });
    const device = await pairMobileDevice(t, syncToken, "peppered-read", undefined, "victor");
    await t.run((ctx) => ctx.db.insert("transactions", { txId: "pepper-row", owner: "victor", date: "2027-01-01", month: "2027-01", merchant: "Synthetic", amountCents: 100n, category: "Groceries", sourceFile: "transactions", updatedAtMs: 1 }));
    const result = await t.query(listTransactions, { viewer: "victor", deviceId: device.deviceId, deviceToken: device.deviceToken });
    expect(result.rows.map((row) => row.txId)).toEqual(["pepper-row"]);
  });

  it("fails closed when a peppered read loses DEVICE_TOKEN_PEPPER", async () => {
    const t = testConvex();
    const syncToken = freshSecret();
    const pepper = freshSecret();
    setDeploymentEnv({ CONVEX_SYNC_TOKEN: syncToken, DEVICE_TOKEN_PEPPER: pepper });
    const device = await pairMobileDevice(t, syncToken, "peppered-read-missing", undefined, "victor");
    delete process.env.DEVICE_TOKEN_PEPPER;
    await expect(
      t.query(listTransactions, { viewer: "victor", deviceId: device.deviceId, deviceToken: device.deviceToken }),
    ).rejects.toThrow(/CONFIG_MISSING/);
  });
});
