// Wave 0 Gate 0A coverage: server paths that no other suite executed.
//
//   1. Dual-token read rotation (CONVEX_READ_TOKEN_NEXT) and CONFIG_MISSING
//      across all three read mirrors (tables, dataFiles, marketQuotes).
//   2. Adult switching, child isolation and tables:getOwnerRevisions.
//   3. All seven cursor-paged read routes, READ_FORBIDDEN, VIEWER_NOT_ALLOWED
//      and CURSOR_INVALID, asserted on the structured error code.
//   4. Contract 3 server write rejections and normalisation for Bitcoin buys
//      and bill pays.
import type { FunctionReference } from "convex/server";
import { beforeEach, describe, expect, it } from "vitest";

import type { DeviceProfile } from "./deviceAuth";
import {
  api as sharedApi,
  freshSecret,
  pairMobileDevice,
  setDeploymentEnv,
  testConvex,
  useIsolatedDeploymentEnv,
} from "./harness.test-utils";

useIsolatedDeploymentEnv();

type T = ReturnType<typeof testConvex>;
type Member = "victor" | "rachel" | "mason" | "maddox";
type Row = Record<string, unknown>;
type PageResult = {
  contractVersion: number;
  owner: Member;
  rows: Row[];
  nextCursor: string | null;
  isDone: boolean;
  domainRevision: number;
  readAuth?: unknown;
};
type RevisionResult = {
  contractVersion: number;
  viewer: Member;
  owners: {
    owner: Member;
    revision: number;
    domains: Record<string, number>;
    updatedAtMs: number;
  }[];
  readAuth?: unknown;
};

const query = <Args extends Record<string, unknown>, Result>(path: string) =>
  path as unknown as FunctionReference<"query", "public", Args, Result>;
const mutation = <Args extends Record<string, unknown>, Result>(path: string) =>
  path as unknown as FunctionReference<"mutation", "public", Args, Result>;

const api = {
  getOwnerRevisions: query<Record<string, unknown>, RevisionResult>(
    "tables:getOwnerRevisions",
  ),
  upsertTodo: mutation<Record<string, unknown>, Row>(
    "tables:upsertTodoFromDevice",
  ),
  upsertBtcBuyAdmin: mutation<Record<string, unknown>, Row>(
    "tables:upsertBtcBuy",
  ),
  upsertBtcBillPayAdmin: mutation<Record<string, unknown>, Row>(
    "tables:upsertBtcBillPay",
  ),
  upsertBtcBuy: mutation<Record<string, unknown>, Row>(
    "tables:upsertBtcBuyFromDevice",
  ),
  deleteBtcBuy: mutation<Record<string, unknown>, Row>(
    "tables:deleteBtcBuyFromDevice",
  ),
  upsertBtcBillPay: mutation<Record<string, unknown>, Row>(
    "tables:upsertBtcBillPayFromDevice",
  ),
};

const PAGED_ROUTES = {
  transactions: query<Record<string, unknown>, PageResult>(
    "tables:listTransactionsPage",
  ),
  income: query<Record<string, unknown>, PageResult>("tables:listIncomePage"),
  todos: query<Record<string, unknown>, PageResult>("tables:listTodosPage"),
  btcBuys: query<Record<string, unknown>, PageResult>(
    "tables:listBtcBuysPage",
  ),
  btcBillPays: query<Record<string, unknown>, PageResult>(
    "tables:listBtcBillPaysPage",
  ),
  btcTransfers: query<Record<string, unknown>, PageResult>(
    "tables:listBtcTransfersPage",
  ),
  btcAccounts: query<Record<string, unknown>, PageResult>(
    "tables:listBtcAccountsPage",
  ),
} as const;
type RouteName = keyof typeof PAGED_ROUTES;

let t: T;
let readToken: string;
let syncToken: string;

beforeEach(() => {
  t = testConvex();
  readToken = freshSecret();
  syncToken = freshSecret();
  setDeploymentEnv({
    CONVEX_READ_TOKEN: readToken,
    CONVEX_SYNC_TOKEN: syncToken,
  });
});

/** The structured ConvexError payload of a rejected call. */
async function errorData(request: Promise<unknown>): Promise<Row> {
  let failure: unknown;
  try {
    await request;
  } catch (error) {
    failure = error;
  }
  if (failure === undefined) throw new Error("Expected the call to reject.");
  const data = (failure as { data?: unknown }).data;
  if (data === null || typeof data !== "object") {
    throw new Error(`Expected a structured ConvexError, got: ${String(failure)}`);
  }
  return data as Row;
}

async function expectCode(
  request: Promise<unknown>,
  code: string,
  entityId?: string,
) {
  const data = await errorData(request);
  expect(data.code).toBe(code);
  if (entityId !== undefined) expect(data.entityId).toBe(entityId);
}

function authArgs(device: { deviceId: string; deviceToken: string }) {
  return { deviceId: device.deviceId, deviceToken: device.deviceToken };
}

async function pairProfile(deviceId: string, profile: DeviceProfile) {
  return await pairMobileDevice(t, syncToken, deviceId, undefined, profile);
}

async function pairWriter(deviceId: string, profile: DeviceProfile) {
  return await pairMobileDevice(
    t,
    syncToken,
    deviceId,
    ["todos:write", "transactions:write", "budget:write", "bitcoin:write"],
    profile,
  );
}

// ─────────────────────────────────────────────────────────────────────────────
// 1. Dual-token rotation and CONFIG_MISSING across the three read mirrors
// ─────────────────────────────────────────────────────────────────────────────

describe("read-token rotation across every read mirror", () => {
  const mirrors: {
    name: string;
    call: (token?: string) => Promise<unknown>;
  }[] = [
    {
      name: "dataFiles:list",
      call: (token) => t.query(sharedApi.list, token === undefined ? {} : { token }),
    },
    {
      name: "tables:getOwnerRevisions",
      call: (token) =>
        t.query(api.getOwnerRevisions, {
          viewer: "victor",
          ...(token === undefined ? {} : { token }),
        }),
    },
    {
      name: "marketQuotes:getSnapshot",
      call: (token) =>
        t.query(
          sharedApi.getMarketQuoteSnapshot,
          token === undefined ? {} : { token },
        ),
    },
  ];

  for (const mirror of mirrors) {
    describe(mirror.name, () => {
      it("accepts the current token while no next token is configured", async () => {
        await expect(mirror.call(readToken)).resolves.toBeDefined();
      });

      it("accepts BOTH the current and the next token during rotation", async () => {
        const nextToken = freshSecret();
        setDeploymentEnv({ CONVEX_READ_TOKEN_NEXT: nextToken });
        await expect(mirror.call(readToken)).resolves.toBeDefined();
        await expect(mirror.call(nextToken)).resolves.toBeDefined();
      });

      it("rejects a wrong or missing token with READ_TOKEN_INVALID", async () => {
        const nextToken = freshSecret();
        setDeploymentEnv({ CONVEX_READ_TOKEN_NEXT: nextToken });
        await expectCode(mirror.call(freshSecret()), "READ_TOKEN_INVALID");
        await expectCode(mirror.call(undefined), "READ_TOKEN_INVALID");
        await expectCode(mirror.call(""), "READ_TOKEN_INVALID");
      });

      it("does not honour a next token that is not configured", async () => {
        // Without CONVEX_READ_TOKEN_NEXT, a token that merely looks like a
        // rotated secret must not authenticate.
        await expectCode(mirror.call(freshSecret()), "READ_TOKEN_INVALID");
      });

      it("fails closed with CONFIG_MISSING when CONVEX_READ_TOKEN is unset", async () => {
        delete process.env.CONVEX_READ_TOKEN;
        await expectCode(mirror.call(readToken), "CONFIG_MISSING");
        await expectCode(mirror.call(undefined), "CONFIG_MISSING");
      });

      it("does not let CONVEX_READ_TOKEN_NEXT stand in for a missing CONVEX_READ_TOKEN", async () => {
        const nextToken = freshSecret();
        delete process.env.CONVEX_READ_TOKEN;
        setDeploymentEnv({ CONVEX_READ_TOKEN_NEXT: nextToken });
        await expectCode(mirror.call(nextToken), "CONFIG_MISSING");
      });
    });
  }
});

// ─────────────────────────────────────────────────────────────────────────────
// 2. Adult switching, child isolation, getOwnerRevisions
// ─────────────────────────────────────────────────────────────────────────────

describe("tables:getOwnerRevisions viewer switching", () => {
  it("lets a bound adult device read as every family member", async () => {
    const adult = await pairProfile("revisions-adult-victor", "victor");
    for (const viewer of ["victor", "rachel", "mason", "maddox"] as const) {
      const result = await t.query(api.getOwnerRevisions, {
        viewer,
        ...authArgs(adult),
      });
      expect(result.contractVersion).toBe(1);
      expect(result.viewer).toBe(viewer);
      expect(result.readAuth).toBeUndefined();
      expect(result.owners.length).toBeGreaterThan(0);
      // The viewer always sees their own revision row.
      expect(result.owners.map((row) => row.owner)).toContain(viewer);
    }
  });

  it("lets a bound rachel device switch to every family member too", async () => {
    const rachel = await pairProfile("revisions-adult-rachel", "rachel");
    for (const viewer of ["victor", "rachel", "mason", "maddox"] as const) {
      const result = await t.query(api.getOwnerRevisions, {
        viewer,
        ...authArgs(rachel),
      });
      expect(result.viewer).toBe(viewer);
    }
  });

  it("scopes a child viewer to its own owner row only", async () => {
    const adult = await pairProfile("revisions-scope-adult", "victor");
    const asMason = await t.query(api.getOwnerRevisions, {
      viewer: "mason",
      ...authArgs(adult),
    });
    expect(asMason.owners.map((row) => row.owner)).toEqual(["mason"]);
    const asVictor = await t.query(api.getOwnerRevisions, {
      viewer: "victor",
      ...authArgs(adult),
    });
    expect(asVictor.owners.map((row) => row.owner).sort()).toEqual(
      ["mason", "maddox", "rachel", "victor"].sort(),
    );
  });

  it("rejects a bound child device reading as an adult with VIEWER_NOT_ALLOWED", async () => {
    for (const profile of ["mason", "maddox"] as const) {
      const child = await pairProfile(`revisions-child-${profile}`, profile);
      for (const viewer of ["victor", "rachel"] as const) {
        const data = await errorData(
          t.query(api.getOwnerRevisions, { viewer, ...authArgs(child) }),
        );
        expect(data.code).toBe("VIEWER_NOT_ALLOWED");
      }
      const otherChild = profile === "mason" ? "maddox" : "mason";
      await expectCode(
        t.query(api.getOwnerRevisions, {
          viewer: otherChild,
          ...authArgs(child),
        }),
        "VIEWER_NOT_ALLOWED",
      );
      await expect(
        t.query(api.getOwnerRevisions, { viewer: profile, ...authArgs(child) }),
      ).resolves.toMatchObject({ viewer: profile });
    }
  });

  it("reports zeroed counters for an owner with no revision state", async () => {
    const result = await t.query(api.getOwnerRevisions, {
      viewer: "mason",
      token: readToken,
    });
    expect(result.owners).toHaveLength(1);
    expect(result.owners[0]).toMatchObject({
      owner: "mason",
      revision: 0,
      updatedAtMs: 0,
    });
    expect(Object.values(result.owners[0]!.domains).every((n) => n === 0)).toBe(
      true,
    );
    expect(result.readAuth).toEqual({ mode: "shared-token", deprecated: true });
  });

  it("returns the bumped counters after a device write", async () => {
    const device = await pairWriter("revisions-writer", "victor");
    const before = await t.query(api.getOwnerRevisions, {
      viewer: "victor",
      ...authArgs(device),
    });
    const victorBefore = before.owners.find((row) => row.owner === "victor")!;

    const write = (id: string) =>
      t.mutation(api.upsertTodo, {
        ...authArgs(device),
        activeProfile: "victor",
        owner: "victor",
        sourceFile: "todos",
        operation: "create",
        todo: { id, owner: "victor", title: id, done: false, flagged: false },
      });
    await write("revision-todo-1");
    const afterOne = await t.query(api.getOwnerRevisions, {
      viewer: "victor",
      ...authArgs(device),
    });
    const victorOne = afterOne.owners.find((row) => row.owner === "victor")!;
    expect(victorOne.revision).toBeGreaterThan(victorBefore.revision);
    expect(victorOne.domains.todos).toBeGreaterThan(victorBefore.domains.todos!);
    expect(victorOne.domains.income).toBe(victorBefore.domains.income);

    await write("revision-todo-2");
    const afterTwo = await t.query(api.getOwnerRevisions, {
      viewer: "victor",
      ...authArgs(device),
    });
    const victorTwo = afterTwo.owners.find((row) => row.owner === "victor")!;
    expect(victorTwo.domains.todos).toBeGreaterThan(victorOne.domains.todos!);
    expect(victorTwo.revision).toBeGreaterThan(victorOne.revision);

    // Another owner's counters do not move.
    const rachelBefore = before.owners.find((row) => row.owner === "rachel")!;
    const rachelAfter = afterTwo.owners.find((row) => row.owner === "rachel")!;
    expect(rachelAfter.domains.todos).toBe(rachelBefore.domains.todos);
  });
});

// ─────────────────────────────────────────────────────────────────────────────
// 3. Paged read routes
// ─────────────────────────────────────────────────────────────────────────────

const DOMAIN_REVISIONS: Record<RouteName, number> = {
  transactions: 7,
  income: 11,
  todos: 12,
  btcBuys: 13,
  btcBillPays: 14,
  btcTransfers: 15,
  btcAccounts: 16,
};

const ID_KEYS = [
  "txId",
  "incomeId",
  "todoId",
  "buyId",
  "billPayId",
  "transferId",
  "key",
  "id",
];

function idOf(row: Row): string {
  for (const key of ID_KEYS) {
    const value = row[key];
    if (typeof value === "string") return value;
  }
  throw new Error(`No id field on projected row: ${Object.keys(row).join(",")}`);
}

const SEEDED_IDS = (route: RouteName, owner: Member) =>
  [0, 1, 2, 3, 4].map((i) => `${route}-${owner}-${i}`);

/** Five rows per owner for every paged table, plus a revision fence. */
async function seedPagedTables(owners: Member[] = ["victor", "mason"]) {
  await t.run(async (ctx) => {
    for (const owner of owners) {
      for (const [i, id] of SEEDED_IDS("transactions", owner).entries()) {
        await ctx.db.insert("transactions", {
          txId: id,
          owner,
          date: `2027-01-0${i + 1}`,
          month: "2027-01",
          merchant: "Synthetic",
          amountCents: 100n,
          category: "Groceries",
          sourceFile: owner === "victor" ? "transactions" : `${owner}-transactions`,
          updatedAtMs: i + 1,
        });
      }
      for (const [i, id] of SEEDED_IDS("income", owner).entries()) {
        await ctx.db.insert("income", {
          sourceKey: `id:${id}`,
          incomeId: id,
          owner,
          date: `2027-01-0${i + 1}`,
          month: "2027-01",
          amountCents: 500n,
          source: "Payroll",
          sourceFile: "income",
          updatedAtMs: i + 1,
        });
      }
      for (const [i, id] of SEEDED_IDS("todos", owner).entries()) {
        await ctx.db.insert("todos", {
          todoId: id,
          owner,
          title: id,
          done: false,
          flagged: false,
          updatedAtMs: i + 1,
          sourceFile: "todos",
        });
      }
      // One finished todo, so the `done` filter has something to exclude.
      await ctx.db.insert("todos", {
        todoId: `todos-${owner}-finished`,
        owner,
        title: "finished",
        done: true,
        flagged: false,
        updatedAtMs: 99,
        sourceFile: "todos",
      });
      for (const [i, id] of SEEDED_IDS("btcBuys", owner).entries()) {
        await ctx.db.insert("btcBuys", {
          buyId: id,
          owner,
          date: `2027-01-0${i + 1}`,
          month: "2027-01",
          source: "river",
          sats: 100n,
          priceUsdCents: 25_000_000n,
          usdCents: 25n,
          sourceFile: owner === "victor" ? "bitcoin-buys" : `${owner}-bitcoin-buys`,
          updatedAtMs: i + 1,
        });
      }
      for (const [i, id] of SEEDED_IDS("btcBillPays", owner).entries()) {
        await ctx.db.insert("btcBillPays", {
          billPayId: id,
          owner,
          date: `2027-01-0${i + 1}`,
          month: "2027-01",
          merchant: "Utility",
          category: "Credit Card Payment",
          budgetEffect: "credit_card_payment",
          amountUsdCents: 100n,
          btcSpentSats: 1_000n,
          btcPriceCents: 10_000_000n,
          feeUsdCents: 0n,
          sourceFile: "bitcoin-bill-pays",
          updatedAtMs: i + 1,
        });
      }
      for (const [i, id] of SEEDED_IDS("btcTransfers", owner).entries()) {
        await ctx.db.insert("btcTransfers", {
          transferId: id,
          owner,
          date: `2027-01-0${i + 1}`,
          month: "2027-01",
          fromAccountKey: "river",
          toAccountKey: "coldcard",
          sats: 10n,
          feeSats: 1n,
          sourceFile: "btc-transfers",
          balancePostingVersion: 1n,
          updatedAtMs: i + 1,
        });
      }
      for (const [i, id] of SEEDED_IDS("btcAccounts", owner).entries()) {
        await ctx.db.insert("btcAccounts", {
          key: id,
          owner,
          label: id,
          custody: "exchange",
          sats: BigInt(i),
          asOf: "2027-01-01T00:00:00.000Z",
          schemaVersion: 2n,
          sourceFile: owner === "victor" ? "btc-balance-snapshot" : "son-balances",
          updatedAtMs: i + 1,
        });
      }
      await ctx.db.insert("ownerRevisionState", {
        owner,
        revision: 100,
        domains: {
          transactions: DOMAIN_REVISIONS.transactions,
          income: DOMAIN_REVISIONS.income,
          todos: DOMAIN_REVISIONS.todos,
          btcBuys: DOMAIN_REVISIONS.btcBuys,
          btcBillPays: DOMAIN_REVISIONS.btcBillPays,
          btcTransfers: DOMAIN_REVISIONS.btcTransfers,
          btcAccounts: DOMAIN_REVISIONS.btcAccounts,
          budget: 0,
          btcBalance: 0,
          balances: 0,
          finance: 0,
        },
        updatedAtMs: 1,
      });
    }
  });
}

/** Route-specific arguments on top of the shared ones. */
function routeArgs(route: RouteName): Row {
  if (route === "todos") return { done: false };
  if (route === "btcBuys" || route === "btcBillPays" || route === "btcTransfers" || route === "btcAccounts") {
    return { scope: "visible" };
  }
  return {};
}

const ROUTE_NAMES = Object.keys(PAGED_ROUTES) as RouteName[];

async function drain(
  route: RouteName,
  base: Row,
  pageSize: number,
): Promise<PageResult[]> {
  const pages: PageResult[] = [];
  let cursor: string | null = null;
  for (let guard = 0; guard < 20; guard += 1) {
    const page: PageResult = await t.query(PAGED_ROUTES[route], {
      ...routeArgs(route),
      ...base,
      cursor,
      pageSize,
    });
    pages.push(page);
    if (page.isDone) return pages;
    cursor = page.nextCursor;
  }
  throw new Error(`${route} never reported isDone`);
}

describe("all seven cursor-paged read routes", () => {
  beforeEach(async () => {
    await seedPagedTables();
  });

  for (const route of ROUTE_NAMES) {
    describe(`tables:list*Page — ${route}`, () => {
      it("drains multi-row pages with a stable cursor and revision fence", async () => {
        const pages = await drain(
          route,
          { viewer: "victor", owner: "victor", token: readToken },
          2,
        );
        expect(pages.map((page) => page.rows.length)).toEqual([2, 2, 1]);
        expect(pages.map((page) => page.isDone)).toEqual([false, false, true]);
        expect(pages[0]!.nextCursor).toEqual(expect.any(String));
        expect(pages[1]!.nextCursor).toEqual(expect.any(String));
        expect(pages[0]!.nextCursor).not.toBe(pages[1]!.nextCursor);
        expect(pages[2]!.nextCursor).toBeNull();
        for (const page of pages) {
          expect(page.contractVersion).toBe(1);
          expect(page.owner).toBe("victor");
          expect(page.domainRevision).toBe(DOMAIN_REVISIONS[route]);
          expect(page.readAuth).toEqual({ mode: "shared-token", deprecated: true });
        }
        const ids = pages.flatMap((page) => page.rows.map(idOf));
        expect(new Set(ids).size).toBe(5);
        expect([...ids].sort()).toEqual([...SEEDED_IDS(route, "victor")].sort());
        // Nothing belonging to another owner (or a finished todo) leaks in.
        expect(ids.every((id) => id.includes("-victor-"))).toBe(true);
      });

      it("returns a single complete page when pageSize covers every row", async () => {
        const pages = await drain(
          route,
          { viewer: "victor", owner: "victor", token: readToken },
          500,
        );
        expect(pages).toHaveLength(1);
        expect(pages[0]!.rows).toHaveLength(5);
        expect(pages[0]!.isDone).toBe(true);
        expect(pages[0]!.nextCursor).toBeNull();
      });

      it("serves a bound device without the shared-token deprecation marker", async () => {
        const adult = await pairProfile(`paged-adult-${route}`, "victor");
        const page = await t.query(PAGED_ROUTES[route], {
          ...routeArgs(route),
          viewer: "victor",
          owner: "victor",
          cursor: null,
          pageSize: 3,
          ...authArgs(adult),
        });
        expect(page.rows).toHaveLength(3);
        expect(page.readAuth).toBeUndefined();
        expect(page.domainRevision).toBe(DOMAIN_REVISIONS[route]);
      });

      it("returns the child's own rows to a bound child device", async () => {
        const child = await pairProfile(`paged-child-${route}`, "mason");
        const pages = await drain(
          route,
          { viewer: "mason", owner: "mason", ...authArgs(child) },
          2,
        );
        const ids = pages.flatMap((page) => page.rows.map(idOf));
        expect([...ids].sort()).toEqual([...SEEDED_IDS(route, "mason")].sort());
      });

      it("rejects a child device asking for an adult owner with READ_FORBIDDEN", async () => {
        const child = await pairProfile(`paged-forbidden-${route}`, "mason");
        const data = await errorData(
          t.query(PAGED_ROUTES[route], {
            ...routeArgs(route),
            viewer: "mason",
            owner: "victor",
            cursor: null,
            pageSize: 2,
            ...authArgs(child),
          }),
        );
        expect(data.code).toBe("READ_FORBIDDEN");
      });

      it("rejects a child device asserting an adult viewer with VIEWER_NOT_ALLOWED", async () => {
        const child = await pairProfile(`paged-viewer-${route}`, "mason");
        const data = await errorData(
          t.query(PAGED_ROUTES[route], {
            ...routeArgs(route),
            viewer: "victor",
            owner: "victor",
            cursor: null,
            pageSize: 2,
            ...authArgs(child),
          }),
        );
        expect(data.code).toBe("VIEWER_NOT_ALLOWED");
      });

      it("rejects a corrupted cursor with CURSOR_INVALID", async () => {
        for (const cursor of ["not-a-cursor", "%%%garbage%%%", "{\"x\":1}"]) {
          const data = await errorData(
            t.query(PAGED_ROUTES[route], {
              ...routeArgs(route),
              viewer: "victor",
              owner: "victor",
              cursor,
              pageSize: 2,
              token: readToken,
            }),
          );
          expect(data.code).toBe("CURSOR_INVALID");
        }
      });

      it("rejects an out-of-range pageSize with PAGE_SIZE_INVALID", async () => {
        for (const pageSize of [0, -1, 501, 1.5]) {
          await expectCode(
            t.query(PAGED_ROUTES[route], {
              ...routeArgs(route),
              viewer: "victor",
              owner: "victor",
              cursor: null,
              pageSize,
              token: readToken,
            }),
            "PAGE_SIZE_INVALID",
          );
        }
      });

      it("honours the shared-token auth gates", async () => {
        await expectCode(
          t.query(PAGED_ROUTES[route], {
            ...routeArgs(route),
            viewer: "victor",
            owner: "victor",
            cursor: null,
            pageSize: 2,
            token: freshSecret(),
          }),
          "READ_TOKEN_INVALID",
        );
        delete process.env.CONVEX_READ_TOKEN;
        await expectCode(
          t.query(PAGED_ROUTES[route], {
            ...routeArgs(route),
            viewer: "victor",
            owner: "victor",
            cursor: null,
            pageSize: 2,
            token: readToken,
          }),
          "CONFIG_MISSING",
        );
      });
    });
  }

  it("lets an adult page a child's rows through the visible scope", async () => {
    const adult = await pairProfile("paged-adult-sees-child", "victor");
    const page = await t.query(PAGED_ROUTES.btcBuys, {
      viewer: "victor",
      owner: "mason",
      scope: "visible",
      cursor: null,
      pageSize: 10,
      ...authArgs(adult),
    });
    expect(page.owner).toBe("mason");
    expect(page.rows.map(idOf).sort()).toEqual(SEEDED_IDS("btcBuys", "mason").sort());
  });

  it("keeps child owners out of the netWorth scope for adults", async () => {
    const adult = await pairProfile("paged-networth-adult", "victor");
    for (const route of [
      "btcBuys",
      "btcBillPays",
      "btcTransfers",
      "btcAccounts",
    ] as const) {
      await expectCode(
        t.query(PAGED_ROUTES[route], {
          viewer: "victor",
          owner: "mason",
          scope: "netWorth",
          cursor: null,
          pageSize: 2,
          ...authArgs(adult),
        }),
        "READ_FORBIDDEN",
      );
      await expect(
        t.query(PAGED_ROUTES[route], {
          viewer: "victor",
          owner: "rachel",
          scope: "netWorth",
          cursor: null,
          pageSize: 2,
          ...authArgs(adult),
        }),
      ).resolves.toMatchObject({ owner: "rachel", rows: [] });
    }
  });

  it("keeps todos profile-bound even for an adult reading a child", async () => {
    const adult = await pairProfile("paged-todos-profile-bound", "victor");
    await expectCode(
      t.query(PAGED_ROUTES.todos, {
        viewer: "victor",
        owner: "mason",
        done: false,
        cursor: null,
        pageSize: 2,
        ...authArgs(adult),
      }),
      "READ_FORBIDDEN",
    );
  });

  it("filters todos by the done flag", async () => {
    const finished = await t.query(PAGED_ROUTES.todos, {
      viewer: "victor",
      owner: "victor",
      done: true,
      cursor: null,
      pageSize: 10,
      token: readToken,
    });
    expect(finished.rows.map(idOf)).toEqual(["todos-victor-finished"]);
  });

  it("returns newest-first rows for the date-ordered routes", async () => {
    for (const route of ["income", "btcBuys", "btcBillPays", "btcTransfers"] as const) {
      const page = await t.query(PAGED_ROUTES[route], {
        ...routeArgs(route),
        viewer: "victor",
        owner: "victor",
        cursor: null,
        pageSize: 2,
        token: readToken,
      });
      expect(page.rows.map(idOf)).toEqual([
        `${route}-victor-4`,
        `${route}-victor-3`,
      ]);
    }
  });

  it("returns btcAccounts in ascending key order", async () => {
    const page = await t.query(PAGED_ROUTES.btcAccounts, {
      ...routeArgs("btcAccounts"),
      viewer: "victor",
      owner: "victor",
      cursor: null,
      pageSize: 2,
      token: readToken,
    });
    expect(page.rows.map(idOf)).toEqual([
      "btcAccounts-victor-0",
      "btcAccounts-victor-1",
    ]);
  });

  it("returns a zero revision fence for an owner with no revision state", async () => {
    await t.run(async (ctx) => {
      const state = await ctx.db
        .query("ownerRevisionState")
        .withIndex("by_owner", (q) => q.eq("owner", "mason"))
        .unique();
      await ctx.db.delete(state!._id);
    });
    const page = await t.query(PAGED_ROUTES.income, {
      viewer: "mason",
      owner: "mason",
      cursor: null,
      pageSize: 2,
      token: readToken,
    });
    expect(page.domainRevision).toBe(0);
  });
});

// ─────────────────────────────────────────────────────────────────────────────
// 4. Contract 3 server write rejections and normalisation
// ─────────────────────────────────────────────────────────────────────────────

const CURRENT_MONTH = new Date().toISOString().slice(0, 7);
const WRITE_DATE = "2026-07-30";

async function seedBudgets() {
  await t.run(async (ctx) => {
    await ctx.db.insert("budgetDocuments", {
      sourceFile: "budget",
      owner: "victor",
      month: CURRENT_MONTH,
      coinbaseOneBalanceCents: 0n,
      categories: [
        { name: "Utilities", icon: "bolt", budgetCents: 40_000n },
        { name: "Groceries", icon: "cart", budgetCents: 20_000n },
      ],
      mtdIncomeCents: 0n,
      ytdIncomeCents: 0n,
      monthlyHistory: [],
      updatedAtMs: 1,
    });
    await ctx.db.insert("budgetDocuments", {
      sourceFile: "mason-budget",
      owner: "mason",
      month: CURRENT_MONTH,
      coinbaseOneBalanceCents: 0n,
      categories: [{ name: "Bills", budgetCents: 50_000n }],
      mtdIncomeCents: 0n,
      ytdIncomeCents: 0n,
      monthlyHistory: [],
      updatedAtMs: 1,
    });
  });
}

/** Household Bitcoin ledger with a River exchange account and a Strike one. */
async function seedHouseholdBtcLedger() {
  await t.run(async (ctx) => {
    await ctx.db.insert("btcBalanceDocuments", {
      sourceFile: "btc-balance-snapshot",
      owner: "victor",
      schemaVersion: 2n,
      asOf: "2026-07-30T00:00:00.000Z",
      accounts: [
        {
          key: "river",
          label: "River",
          custody: "exchange",
          sats: 1_000_000n,
          fiatCents: 1_000n,
        },
        {
          key: "strike",
          label: "Strike",
          custody: "exchange",
          sats: 500_000n,
          fiatCents: 500n,
        },
      ],
      totals: {
        sats: 1_500_000n,
        fiatCents: 1_500n,
        exchangeSats: 1_500_000n,
        selfCustodySats: 0n,
      },
      postingActivatedAtMs: 1,
      updatedAtMs: 1,
    });
    for (const [key, label, sats] of [
      ["river", "River", 1_000_000n],
      ["strike", "Strike", 500_000n],
    ] as const) {
      await ctx.db.insert("btcAccounts", {
        key,
        owner: "victor",
        label,
        custody: "exchange",
        sats,
        fiatCents: 0n,
        asOf: "2026-07-30T00:00:00.000Z",
        schemaVersion: 2n,
        sourceFile: "btc-balance-snapshot",
        updatedAtMs: 1,
      });
    }
  });
}

async function accountSats(): Promise<Record<string, bigint>> {
  return await t.run(async (ctx) => {
    const document = await ctx.db
      .query("btcBalanceDocuments")
      .withIndex("by_source_file", (q) =>
        q.eq("sourceFile", "btc-balance-snapshot"),
      )
      .unique();
    const mirrors = await ctx.db.query("btcAccounts").collect();
    const result: Record<string, bigint> = {};
    for (const account of document!.accounts) {
      result[account.key] = account.sats;
      const mirror = mirrors.find(
        (row) => row.owner === "victor" && row.key === account.key,
      );
      // The document and its row mirror must never disagree.
      expect(mirror?.sats).toBe(account.sats);
    }
    return result;
  });
}

async function storedBuy(buyId: string, sourceFile = "bitcoin-buys") {
  return await t.run((ctx) =>
    ctx.db
      .query("btcBuys")
      .withIndex("by_source_buy_id", (q) =>
        q.eq("sourceFile", sourceFile).eq("buyId", buyId),
      )
      .unique(),
  );
}

async function storedBillPay(billPayId: string) {
  return await t.run((ctx) =>
    ctx.db
      .query("btcBillPays")
      .withIndex("by_source_bill_pay_id", (q) =>
        q.eq("sourceFile", "bitcoin-bill-pays").eq("billPayId", billPayId),
      )
      .unique(),
  );
}

const goodBuy = (id: string, extra: Row = {}) => ({
  id,
  owner: "victor" as const,
  date: WRITE_DATE,
  source: "river",
  sats: 100n,
  priceUsdCents: 25_000_000n,
  usdCents: 25n,
  ...extra,
});

const goodBillPay = (id: string, extra: Row = {}) => ({
  id,
  owner: "victor" as const,
  date: WRITE_DATE,
  merchant: "Electric",
  category: "Utilities",
  budgetEffect: "budget_category" as const,
  platform: "river_bitcoin_bill_pay",
  amountUsdCents: 100n,
  btcSpentSats: 1_000n,
  btcPriceCents: 10_000_000n,
  feeUsdCents: 0n,
  ...extra,
});

describe("Bitcoin buy write rejections", () => {
  beforeEach(async () => {
    await seedBudgets();
    await seedHouseholdBtcLedger();
  });

  it("rejects an inconsistent sats/price/dollars tuple from a device with INCONSISTENT_BTC_TUPLE", async () => {
    const device = await pairWriter("buy-tuple-device", "victor");
    await expectCode(
      t.mutation(api.upsertBtcBuy, {
        ...authArgs(device),
        owner: "victor",
        sourceFile: "bitcoin-buys",
        buy: goodBuy("buy-bad-tuple", { usdCents: 5_000n }),
      }),
      "INCONSISTENT_BTC_TUPLE",
      "buy-bad-tuple",
    );
    expect(await storedBuy("buy-bad-tuple")).toBeNull();
    expect(await accountSats()).toEqual({ river: 1_000_000n, strike: 500_000n });
  });

  it("rejects an inconsistent tuple on the admin route too", async () => {
    await expectCode(
      t.mutation(api.upsertBtcBuyAdmin, {
        token: syncToken,
        sourceFile: "bitcoin-buys",
        buy: {
          id: "admin-bad-tuple",
          date: WRITE_DATE,
          source: "river",
          sats: 100n,
          priceUsdCents: 25_000_000n,
          usdCents: 5_000n,
        },
      }),
      "INCONSISTENT_BTC_TUPLE",
      "admin-bad-tuple",
    );
    expect(await storedBuy("admin-bad-tuple")).toBeNull();
  });

  it("rejects an edit that makes an existing buy inconsistent", async () => {
    const device = await pairWriter("buy-tuple-edit-device", "victor");
    const request = {
      ...authArgs(device),
      owner: "victor",
      sourceFile: "bitcoin-buys",
    };
    await t.mutation(api.upsertBtcBuy, {
      ...request,
      buy: goodBuy("buy-edit-tuple"),
    });
    const stored = await storedBuy("buy-edit-tuple");
    await expectCode(
      t.mutation(api.upsertBtcBuy, {
        ...request,
        baseUpdatedAtMs: stored!.updatedAtMs,
        buy: goodBuy("buy-edit-tuple", { usdCents: 5_000n }),
      }),
      "INCONSISTENT_BTC_TUPLE",
      "buy-edit-tuple",
    );
    expect((await storedBuy("buy-edit-tuple"))!.usdCents).toBe(25n);
  });

  it("rejects posting to a non-existent account with ACCOUNT_NOT_FOUND", async () => {
    const device = await pairWriter("buy-missing-account-device", "victor");
    await expectCode(
      t.mutation(api.upsertBtcBuy, {
        ...authArgs(device),
        owner: "victor",
        sourceFile: "bitcoin-buys",
        buy: goodBuy("buy-missing-account", { accountKey: "does-not-exist" }),
      }),
      "ACCOUNT_NOT_FOUND",
    );
    expect(await storedBuy("buy-missing-account")).toBeNull();
    expect(await accountSats()).toEqual({ river: 1_000_000n, strike: 500_000n });
  });

  it("rejects changing the accountKey of an already-posted buy with ACCOUNT_IMMUTABLE", async () => {
    const device = await pairWriter("buy-immutable-device", "victor");
    const request = {
      ...authArgs(device),
      owner: "victor",
      sourceFile: "bitcoin-buys",
    };
    await t.mutation(api.upsertBtcBuy, {
      ...request,
      buy: goodBuy("buy-immutable", { accountKey: "river" }),
    });
    const stored = await storedBuy("buy-immutable");
    expect(stored).toMatchObject({
      balanceAccountKey: "river",
      balancePostingVersion: 1n,
    });
    await expectCode(
      t.mutation(api.upsertBtcBuy, {
        ...request,
        baseUpdatedAtMs: stored!.updatedAtMs,
        buy: goodBuy("buy-immutable", { accountKey: "strike" }),
      }),
      "ACCOUNT_IMMUTABLE",
      "buy-immutable",
    );
    expect((await storedBuy("buy-immutable"))!.balanceAccountKey).toBe("river");
    expect(await accountSats()).toEqual({ river: 1_000_100n, strike: 500_000n });
  });

  it("posts a buy to a selected non-River account and reverses it on delete", async () => {
    const device = await pairWriter("buy-strike-device", "victor");
    const request = {
      ...authArgs(device),
      owner: "victor",
      sourceFile: "bitcoin-buys",
    };
    await expect(
      t.mutation(api.upsertBtcBuy, {
        ...request,
        buy: goodBuy("buy-strike", { source: "strike", accountKey: "strike" }),
      }),
    ).resolves.toMatchObject({ ok: true, outcome: "inserted" });
    expect(await accountSats()).toEqual({ river: 1_000_000n, strike: 500_100n });
    const stored = await storedBuy("buy-strike");
    expect(stored).toMatchObject({
      balanceAccountKey: "strike",
      balancePostingVersion: 1n,
    });

    await expect(
      t.mutation(api.deleteBtcBuy, {
        ...request,
        entityId: "buy-strike",
        baseUpdatedAtMs: stored!.updatedAtMs,
      }),
    ).resolves.toMatchObject({ ok: true, removed: true });
    expect(await accountSats()).toEqual({ river: 1_000_000n, strike: 500_000n });
    expect(await storedBuy("buy-strike")).toBeNull();
  });

  it("defaults an unselected buy to the River account", async () => {
    const device = await pairWriter("buy-default-river-device", "victor");
    await t.mutation(api.upsertBtcBuy, {
      ...authArgs(device),
      owner: "victor",
      sourceFile: "bitcoin-buys",
      buy: goodBuy("buy-default-river"),
    });
    expect((await storedBuy("buy-default-river"))!.balanceAccountKey).toBe("river");
    expect(await accountSats()).toEqual({ river: 1_000_100n, strike: 500_000n });
  });

  it("rejects malformed account keys before any posting", async () => {
    const device = await pairWriter("buy-bad-key-device", "victor");
    for (const accountKey of [" river", "river ", "x".repeat(129)]) {
      await expectCode(
        t.mutation(api.upsertBtcBuy, {
          ...authArgs(device),
          owner: "victor",
          sourceFile: "bitcoin-buys",
          buy: goodBuy("buy-bad-key", { accountKey }),
        }),
        "VALIDATION_FAILED",
      );
    }
    expect(await storedBuy("buy-bad-key")).toBeNull();
  });

  it("rejects an account selection on a child buy", async () => {
    const device = await pairWriter("buy-child-account-device", "mason");
    await expectCode(
      t.mutation(api.upsertBtcBuy, {
        ...authArgs(device),
        owner: "mason",
        sourceFile: "mason-bitcoin-buys",
        buy: goodBuy("buy-child-account", {
          owner: "mason",
          accountKey: "river",
        }),
      }),
      "VALIDATION_FAILED",
    );
    expect(await storedBuy("buy-child-account", "mason-bitcoin-buys")).toBeNull();
    expect(await accountSats()).toEqual({ river: 1_000_000n, strike: 500_000n });
  });
});

describe("Bitcoin bill-pay write rejections and category normalisation", () => {
  beforeEach(async () => {
    await seedBudgets();
    await seedHouseholdBtcLedger();
  });

  it("rejects an inconsistent bill-pay tuple from a device with INCONSISTENT_BTC_TUPLE", async () => {
    const device = await pairWriter("bill-tuple-device", "victor");
    await expectCode(
      t.mutation(api.upsertBtcBillPay, {
        ...authArgs(device),
        owner: "victor",
        sourceFile: "bitcoin-bill-pays",
        billPay: goodBillPay("bill-bad-tuple", { amountUsdCents: 5_000n }),
      }),
      "INCONSISTENT_BTC_TUPLE",
      "bill-bad-tuple",
    );
    expect(await storedBillPay("bill-bad-tuple")).toBeNull();
    expect(await accountSats()).toEqual({ river: 1_000_000n, strike: 500_000n });
  });

  it("rejects an inconsistent bill-pay tuple on the admin route too", async () => {
    await expectCode(
      t.mutation(api.upsertBtcBillPayAdmin, {
        token: syncToken,
        sourceFile: "bitcoin-bill-pays",
        billPay: {
          id: "admin-bill-bad-tuple",
          date: WRITE_DATE,
          merchant: "Electric",
          category: "Utilities",
          budgetEffect: "budget_category",
          platform: "river_bitcoin_bill_pay",
          amountUsdCents: 5_000n,
          btcSpentSats: 1_000n,
          btcPriceCents: 10_000_000n,
          feeUsdCents: 0n,
        },
      }),
      "INCONSISTENT_BTC_TUPLE",
      "admin-bill-bad-tuple",
    );
    expect(await storedBillPay("admin-bill-bad-tuple")).toBeNull();
  });

  it("counts the fee toward the bill-pay tuple", async () => {
    const device = await pairWriter("bill-fee-device", "victor");
    // 1,000 sats at $100k is $1.00. A $5.00 fee makes the total disagree.
    await expectCode(
      t.mutation(api.upsertBtcBillPay, {
        ...authArgs(device),
        owner: "victor",
        sourceFile: "bitcoin-bill-pays",
        billPay: goodBillPay("bill-fee-mismatch", { feeUsdCents: 500n }),
      }),
      "INCONSISTENT_BTC_TUPLE",
    );
    // Splitting $1.00 into amount + fee still agrees.
    await expect(
      t.mutation(api.upsertBtcBillPay, {
        ...authArgs(device),
        owner: "victor",
        sourceFile: "bitcoin-bill-pays",
        billPay: goodBillPay("bill-fee-split", {
          amountUsdCents: 90n,
          feeUsdCents: 10n,
        }),
      }),
    ).resolves.toMatchObject({ ok: true, outcome: "inserted" });
  });

  it("rejects a typo'd budget category with CATEGORY_NOT_IN_BUDGET", async () => {
    const device = await pairWriter("bill-typo-device", "victor");
    await expectCode(
      t.mutation(api.upsertBtcBillPay, {
        ...authArgs(device),
        owner: "victor",
        sourceFile: "bitcoin-bill-pays",
        billPay: goodBillPay("bill-typo", { category: "Utilites" }),
      }),
      "CATEGORY_NOT_IN_BUDGET",
      "Utilites",
    );
    expect(await storedBillPay("bill-typo")).toBeNull();
  });

  it("normalises a case-folded category to the budget's spelling", async () => {
    const device = await pairWriter("bill-fold-device", "victor");
    for (const [id, spelled] of [
      ["bill-fold-lower", "utilities"],
      ["bill-fold-upper", "UTILITIES"],
      ["bill-fold-padded", "  utilities  "],
    ] as const) {
      await expect(
        t.mutation(api.upsertBtcBillPay, {
          ...authArgs(device),
          owner: "victor",
          sourceFile: "bitcoin-bill-pays",
          billPay: goodBillPay(id, { category: spelled }),
        }),
      ).resolves.toMatchObject({ ok: true, outcome: "inserted" });
      expect((await storedBillPay(id))!.category).toBe("Utilities");
    }
  });

  it("normalises on the admin route as well", async () => {
    await t.mutation(api.upsertBtcBillPayAdmin, {
      token: syncToken,
      sourceFile: "bitcoin-bill-pays",
      billPay: {
        id: "admin-bill-fold",
        date: WRITE_DATE,
        merchant: "Electric",
        category: "utilities",
        budgetEffect: "budget_category",
        platform: "river_bitcoin_bill_pay",
        amountUsdCents: 100n,
        btcSpentSats: 1_000n,
        btcPriceCents: 10_000_000n,
        feeUsdCents: 0n,
      },
    });
    expect((await storedBillPay("admin-bill-fold"))!.category).toBe("Utilities");
  });

  it("ignores the client category for credit-card-payment bill pays", async () => {
    const device = await pairWriter("bill-card-device", "victor");
    await expect(
      t.mutation(api.upsertBtcBillPay, {
        ...authArgs(device),
        owner: "victor",
        sourceFile: "bitcoin-bill-pays",
        billPay: goodBillPay("bill-card", {
          category: "Not A Budget Category",
          budgetEffect: "credit_card_payment",
        }),
      }),
    ).resolves.toMatchObject({ ok: true, outcome: "inserted" });
    expect((await storedBillPay("bill-card"))!.category).toBe("Credit Card Payment");
  });

  it("rejects a budget-category bill pay when the owner has no budget document", async () => {
    await t.run(async (ctx) => {
      const budget = await ctx.db
        .query("budgetDocuments")
        .withIndex("by_source_file", (q) => q.eq("sourceFile", "budget"))
        .unique();
      await ctx.db.delete(budget!._id);
    });
    const device = await pairWriter("bill-no-budget-device", "victor");
    await expectCode(
      t.mutation(api.upsertBtcBillPay, {
        ...authArgs(device),
        owner: "victor",
        sourceFile: "bitcoin-bill-pays",
        billPay: goodBillPay("bill-no-budget"),
      }),
      "CATEGORY_NOT_IN_BUDGET",
    );
  });

  it("validates a Mason budget-category bill pay against Mason's own budget", async () => {
    // Mason's budget has "Bills" but not the adult "Utilities" category.
    await expectCode(
      t.mutation(api.upsertBtcBillPayAdmin, {
        token: syncToken,
        sourceFile: "bitcoin-bill-pays",
        billPay: {
          id: "mason-bill-adult-category",
          owner: "mason",
          date: WRITE_DATE,
          merchant: "Electric",
          category: "Utilities",
          budgetEffect: "budget_category",
          platform: "river_bitcoin_bill_pay",
          amountUsdCents: 100n,
          btcSpentSats: 1_000n,
          btcPriceCents: 10_000_000n,
          feeUsdCents: 0n,
        },
      }),
      "CATEGORY_NOT_IN_BUDGET",
    );
    await t.mutation(api.upsertBtcBillPayAdmin, {
      token: syncToken,
      sourceFile: "bitcoin-bill-pays",
      billPay: {
        id: "mason-bill-own-category",
        owner: "mason",
        date: WRITE_DATE,
        merchant: "Phone",
        category: "bills",
        budgetEffect: "budget_category",
        platform: "river_bitcoin_bill_pay",
        amountUsdCents: 100n,
        btcSpentSats: 1_000n,
        btcPriceCents: 10_000_000n,
        feeUsdCents: 0n,
      },
    });
    const stored = await storedBillPay("mason-bill-own-category");
    expect(stored).toMatchObject({ owner: "mason", category: "Bills" });
  });

  it("validates a Maddox budget-category bill pay against Maddox's budget and rejects a missing category", async () => {
    await expectCode(
      t.mutation(api.upsertBtcBillPayAdmin, {
        token: syncToken,
        sourceFile: "bitcoin-bill-pays",
        billPay: {
          id: "maddox-bill-missing-category",
          owner: "maddox",
          date: WRITE_DATE,
          merchant: "Phone",
          category: "Bills",
          budgetEffect: "budget_category",
          platform: "river_bitcoin_bill_pay",
          amountUsdCents: 100n,
          btcSpentSats: 1_000n,
          btcPriceCents: 10_000_000n,
          feeUsdCents: 0n,
        },
      }),
      "CATEGORY_NOT_IN_BUDGET",
    );
    expect(await storedBillPay("maddox-bill-missing-category")).toBeNull();
  });
});
