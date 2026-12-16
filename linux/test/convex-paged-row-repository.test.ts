import { describe, expect, it } from "vitest"

import { createConvexRowRepository } from "../electron/convexRows.ts"
import { resolveRemoteReadSettings } from "../electron/convexRead.ts"

const settings = resolveRemoteReadSettings({
  VOGEL_VAULT_REMOTE_READ: "1",
  VOGEL_VAULT_CONVEX_URL: "https://victors-macbook-pro.tail69757d.ts.net",
  VOGEL_VAULT_CONVEX_READ_TOKEN: "paged-test-token",
})

function int64(value: bigint): { readonly $integer: string } {
  const bytes = Buffer.alloc(8)
  bytes.writeBigInt64LE(value)
  return { $integer: bytes.toString("base64") }
}

function success(value: unknown) {
  return {
    httpStatus: 200,
    body: JSON.stringify({ status: "success", value }),
  }
}

function dateFor(index: number): string {
  const date = new Date(Date.UTC(2025, 0, 1))
  date.setUTCDate(date.getUTCDate() + (index % 730))
  return date.toISOString().slice(0, 10)
}

function transaction(owner: string, index: number): Record<string, unknown> {
  const date = dateFor(index)
  const amount = 100 + ((index * 37) % 9_900)
  return {
    txId: `syn-transactions-${owner}-${String(index).padStart(5, "0")}`,
    owner,
    date,
    month: date.slice(0, 7),
    merchant: `Synthetic Merchant ${String(index % 53).padStart(4, "0")}`,
    amountCents: int64(BigInt(amount)),
    category: "Other",
    updatedAtMs: index,
  }
}

function todo(owner: string, done: boolean, index: number): Record<string, unknown> {
  return {
    todoId: `syn-todos-${owner}-${done ? "done" : "open"}-${String(index).padStart(5, "0")}`,
    owner,
    title: `Synthetic todo ${index}`,
    done,
    flagged: false,
    updatedAtMs: index % 19,
  }
}

function pageArgs(call: Record<string, unknown>): Record<string, unknown> {
  return call["args"] as Record<string, unknown>
}

function repositoryForPages(
  rowsFor: (args: Record<string, unknown>) => readonly Record<string, unknown>[],
  revisionFor: (args: Record<string, unknown>) => number = () => 1,
  calls: Array<Record<string, unknown>> = [],
  finalCursor: string | null = null,
) {
  return {
    calls,
    repository: createConvexRowRepository({
      configuration: () => ({ generation: 1, settings }),
      post: async (_endpoint, body) => {
        const request = JSON.parse(body) as { path: string; args: Record<string, unknown> }
        calls.push(request)
        const args = request.args
        const rows = rowsFor(args)
        const start = args.cursor === null ? 0 : Number(args.cursor)
        const end = Math.min(start + 250, rows.length)
        return success({
          contractVersion: 1,
          owner: args.owner,
          rows: rows.slice(start, end),
          nextCursor: end < rows.length ? String(end) : finalCursor,
          isDone: end >= rows.length,
          domainRevision: revisionFor(args),
        })
      },
    }),
  }
}

describe("Linux paged row transport", () => {
  it("never sends month on paged transaction or income queries and filters the month on the client", async () => {
    const pagedTransactions = repositoryForPages((args) => args.owner !== "victor" ? [] : [
      transaction("victor", 0),
      { ...transaction("victor", 1), txId: "syn-month-other", date: "2025-02-03", month: "2025-02" },
    ])
    const transactions = await pagedTransactions.repository.query({ kind: "transactions", month: "2025-02" }, "victor")
    expect(transactions.status).toBe("ok")
    if (transactions.status !== "ok" || transactions.kind !== "transactions") throw new Error("transactions failed")
    expect(transactions.rows.map((row) => row.txId)).toEqual(["syn-month-other"])
    expect(pagedTransactions.calls.length).toBeGreaterThan(0)
    for (const call of pagedTransactions.calls) {
      expect(call.path).toBe("tables:listTransactionsPage")
      expect(Object.keys(pageArgs(call)).sort()).toEqual(["cursor", "owner", "pageSize", "token", "viewer"])
    }

    const incomeRow = (id: string, date: string): Record<string, unknown> => ({
      incomeId: id,
      owner: "victor",
      date,
      month: date.slice(0, 7),
      amountCents: int64(1_000n),
      source: "payroll",
      updatedAtMs: 1,
    })
    const pagedIncome = repositoryForPages((args) => args.owner !== "victor" ? [] : [
      incomeRow("income-jan", "2026-01-05"),
      incomeRow("income-feb", "2026-02-05"),
    ])
    const income = await pagedIncome.repository.query({ kind: "income", month: "2026-01" }, "victor")
    expect(income.status).toBe("ok")
    if (income.status !== "ok" || income.kind !== "income") throw new Error("income failed")
    expect(income.rows.map((row) => row.incomeId)).toEqual(["income-jan"])
    expect(pagedIncome.calls.length).toBeGreaterThan(0)
    for (const call of pagedIncome.calls) {
      expect(call.path).toBe("tables:listIncomePage")
      expect(Object.keys(pageArgs(call)).sort()).toEqual(["cursor", "owner", "pageSize", "token", "viewer"])
    }
  })

  it("assembles 2,150 transactions and both 1,005-row todo partitions", async () => {
    const transactionRows = new Map<string, readonly Record<string, unknown>[]>([
      ["victor", Array.from({ length: 1_400 }, (_, index) => transaction("victor", index))],
      ["rachel", []],
      ["mason", Array.from({ length: 700 }, (_, index) => transaction("mason", index))],
      ["maddox", Array.from({ length: 50 }, (_, index) => transaction("maddox", index))],
    ])
    const transactionRead = repositoryForPages((args) => transactionRows.get(String(args.owner)) ?? [])
    const transactions = await transactionRead.repository.query({ kind: "transactions" }, "victor")
    expect(transactions.status).toBe("ok")
    if (transactions.status !== "ok" || transactions.kind !== "transactions") throw new Error("transactions failed")
    expect(transactions.rows).toHaveLength(2_150)
    const expectedTransactionSum = [...transactionRows.values()].flat().reduce(
      (sum, row) => sum + BigInt(100 + ((Number(String(row.txId).slice(-5)) * 37) % 9_900)),
      0n,
    )
    expect(transactions.rows.reduce((sum, row) => sum + row.amountCents, 0n)).toBe(expectedTransactionSum)
    const expectedTransactions = [...transactionRows.values()].flat().map((row) => ({
      id: String(row.txId),
      date: String(row.date),
    })).sort((left, right) => right.date.localeCompare(left.date) || right.id.localeCompare(left.id))
    expect(transactions.rows.map((row) => row.txId)).toEqual(expectedTransactions.map((row) => row.id))
    expect(transactionRead.calls.every((call) => call.path === "tables:listTransactionsPage")).toBe(true)
    expect(transactionRead.calls.every((call) => pageArgs(call).pageSize === 250 && pageArgs(call).token === "paged-test-token")).toBe(true)

    const todoRows = new Map<string, readonly Record<string, unknown>[]>([
      ["victor:false", Array.from({ length: 1_005 }, (_, index) => todo("victor", false, index))],
      ["victor:true", Array.from({ length: 1_005 }, (_, index) => todo("victor", true, index))],
    ])
    const todoRead = repositoryForPages((args) => todoRows.get(`${args.owner}:${args.done}`) ?? [])
    const todos = await todoRead.repository.query({ kind: "todos" }, "victor")
    expect(todos.status).toBe("ok")
    if (todos.status !== "ok" || todos.kind !== "todos") throw new Error("todos failed")
    expect(todos.rows).toHaveLength(2_010)
    expect(todos.rows.filter((row) => !row.done)).toHaveLength(1_005)
    expect(todos.rows.filter((row) => row.done)).toHaveLength(1_005)
    const expectedTodos = [...todoRows.values()].flat().sort(
      (left, right) => Number(right.updatedAtMs) - Number(left.updatedAtMs)
        || String(right.todoId).localeCompare(String(left.todoId)),
    )
    expect(todos.rows.map((row) => row.todoId)).toEqual(expectedTodos.map((row) => String(row.todoId)))
    expect(todoRead.calls.filter((call) => call.path === "tables:listTodosPage")).not.toHaveLength(0)
  })

  it("marks limit-bounded paged reads incomplete with the exact truncated count, and unbounded reads complete", async () => {
    const rows = Array.from({ length: 12 }, (_, index) => transaction("mason", index))
    const bounded = await repositoryForPages(() => rows).repository.query({ kind: "transactions", limit: 5 }, "mason")
    expect(bounded.status).toBe("ok")
    if (bounded.status !== "ok" || bounded.kind !== "transactions") throw new Error("bounded read failed")
    expect(bounded.rows).toHaveLength(5)
    expect(bounded.complete).toBe(false)

    const unbounded = await repositoryForPages(() => rows).repository.query({ kind: "transactions" }, "mason")
    expect(unbounded.status).toBe("ok")
    if (unbounded.status !== "ok" || unbounded.kind !== "transactions") throw new Error("unbounded read failed")
    expect(unbounded.rows).toHaveLength(12)
    expect(unbounded.complete).toBe(true)

    const todoRows = Array.from({ length: 6 }, (_, index) => todo("mason", false, index))
    const boundedTodos = await repositoryForPages((args) => args.owner === "mason" && args.done === false ? todoRows : [])
      .repository.query({ kind: "todos", done: false, limit: 2 }, "mason")
    expect(boundedTodos.status).toBe("ok")
    if (boundedTodos.status !== "ok" || boundedTodos.kind !== "todos") throw new Error("bounded todos failed")
    expect(boundedTodos.rows).toHaveLength(2)
    expect(boundedTodos.complete).toBe(false)
  })

  it("restarts from the first owner when a page revision changes", async () => {
    const rows = Array.from({ length: 501 }, (_, index) => transaction("mason", index))
    let injected = false
    const read = repositoryForPages(
      () => rows,
      (args) => {
        if (!injected && args.cursor === "250") {
          injected = true
          return 2
        }
        return 1
      },
    )
    const result = await read.repository.query({ kind: "transactions" }, "mason")
    expect(result.status).toBe("ok")
    if (result.status !== "ok" || result.kind !== "transactions") throw new Error("restart failed")
    expect(result.rows).toHaveLength(501)
    expect(read.calls.filter((call) => pageArgs(call).cursor === null)).toHaveLength(2)
  })

  it("rejects an opaque cursor on a final page", async () => {
    const read = repositoryForPages(() => [transaction("mason", 0)], () => 1, [], "opaque-end-cursor")
    const result = await read.repository.query({ kind: "transactions" }, "mason")
    expect(result).toEqual({ status: "error", code: "invalid-response" })
    expect(read.calls).toHaveLength(1)
    expect(pageArgs(read.calls[0] ?? {}).cursor).toBeNull()
  })

  it("falls back only when the paged function is missing", async () => {
    const calls: Array<Record<string, unknown>> = []
    const repository = createConvexRowRepository({
      configuration: () => ({ generation: 1, settings }),
      post: async (_endpoint, body) => {
        const request = JSON.parse(body) as Record<string, unknown>
        calls.push(request)
        if (request.path === "tables:listTransactionsPage") {
          return {
            httpStatus: 200,
            body: JSON.stringify({
              status: "error",
              errorMessage: "Could not find public function for 'tables:listTransactionsPage'",
            }),
          }
        }
        return success({ complete: true, rows: [transaction("mason", 0)] })
      },
    })
    await expect(repository.query({ kind: "transactions" }, "mason")).resolves.toMatchObject({
      status: "ok",
      kind: "transactions",
      rows: [{ txId: "syn-transactions-mason-00000" }],
    })
    expect(calls.map((call) => call.path)).toEqual([
      "tables:listTransactionsPage",
      "tables:listTransactions",
    ])
  })

  it("does not use the legacy fallback for auth or transport failures", async () => {
    const authCalls: Array<Record<string, unknown>> = []
    const authRepository = createConvexRowRepository({
      configuration: () => ({ generation: 1, settings }),
      post: async (_endpoint, body) => {
        authCalls.push(JSON.parse(body) as Record<string, unknown>)
        return {
          httpStatus: 200,
          body: JSON.stringify({
            status: "error",
            errorData: { code: "READ_TOKEN_INVALID", message: "redacted" },
          }),
        }
      },
    })
    await expect(authRepository.query({ kind: "transactions" }, "mason")).resolves.toEqual({
      status: "error",
      code: "unauthorized",
    })
    expect(authCalls).toHaveLength(1)

    const transportCalls: Array<Record<string, unknown>> = []
    const transportRepository = createConvexRowRepository({
      configuration: () => ({ generation: 1, settings }),
      post: async (_endpoint, body) => {
        transportCalls.push(JSON.parse(body) as Record<string, unknown>)
        throw new Error("transport failed")
      },
    })
    await expect(transportRepository.query({ kind: "transactions" }, "mason")).resolves.toEqual({
      status: "error",
      code: "unavailable",
    })
    expect(transportCalls).toHaveLength(1)
  })

  it("fails closed after 200 pages for one owner", async () => {
    const rows = Array.from({ length: 50_001 }, (_, index) => transaction("mason", index))
    const read = repositoryForPages(() => rows)
    await expect(read.repository.query({ kind: "transactions" }, "mason")).resolves.toEqual({
      status: "error",
      code: "invalid-response",
    })
    expect(read.calls).toHaveLength(201)
  })
})
