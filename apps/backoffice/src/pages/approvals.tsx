import { useQuery } from "@tanstack/react-query";
import { Button, Form, Input, Popconfirm, Space, Table, Tabs, Tooltip, Typography } from "antd";
import { type Schemas, api, idempotent, unwrap } from "../api/client";
import { ActionButton, useAction, useOperator } from "../components/actions";

type Approval = Schemas["Approval"];

/** What an approval will do, in one line, naming escrows by reference and phones by label where the API knows them. */
export function describe(approval: Pick<Approval, "action" | "payload" | "escrowReference" | "deviceLabel">): string {
  const p = approval.payload as Record<string, unknown>;
  const s = (key: string) => (key === "escrowId" && approval.escrowReference) || String(p[key] ?? "");
  switch (approval.action) {
    case "SET_FLAG":
      return `Set ${s("key")} to ${s("enabled")}`;
    case "SET_LIMIT":
      return `Set ${s("name")} to ${(Number(p.value) / 100).toLocaleString("en-US")} ETB`;
    case "RESOLVE_DISPUTE":
      return `${s("outcome") === "RELEASE" ? "Release" : "Refund"} disputed escrow ${s("escrowId")}`;
    case "PAYOUT_EXECUTED":
      return `UNKNOWN payout ${s("intentId").slice(0, 8)} was paid (${s("providerReference")})`;
    case "PAYOUT_NOT_EXECUTED":
      return `UNKNOWN payout ${s("intentId").slice(0, 8)} was not paid`;
    case "ALLOCATE_RECEIPT":
      return `Fund escrow ${s("escrowId")} from receipt ${s("transactionId")}`;
    case "RETURN_RECEIPT":
      return `Return receipt ${s("transactionId")} to ${s("destination").slice(0, 2)}******${s("destination").slice(-2)}`;
    case "ASSIGN_PAYOUT_DEVICE":
      return `Make ${approval.deviceLabel ?? `device ${s("deviceId")}`} pay out from wallet ${s("wallet")}`;
    case "RECORD_RECEIPT":
      return (
        `Record ${s("amount")} ETB received (${s("transactionId")})` +
        (p.escrowId ? `, funding escrow ${s("escrowId")}` : "")
      );
    default:
      return `${approval.action} ${JSON.stringify(p)}`;
  }
}

/**
 * Maker-checker. A request is decided by a different operator: its maker sees Approve and Reject disabled and can
 * only cancel it. admin-api enforces the same rule; the console just does not offer what would be refused.
 */
export function Approvals() {
  const me = useOperator();
  const { data, isLoading } = useQuery({
    queryKey: ["approvals"],
    queryFn: () => unwrap(api.GET("/admin/v1/approvals")),
  });
  const approve = useAction(
    ({ id, note }: { id: string; note?: string }) =>
      unwrap(api.POST("/admin/v1/approvals/{approvalId}/approve", { params: { header: idempotent(), path: { approvalId: id } }, body: { note } })),
    "Approved and carried out.",
  );
  const reject = useAction(
    ({ id, note }: { id: string; note: string }) =>
      unwrap(api.POST("/admin/v1/approvals/{approvalId}/reject", { params: { header: idempotent(), path: { approvalId: id } }, body: { note } })),
    "Rejected.",
  );
  const cancel = useAction(
    (id: string) => unwrap(api.POST("/admin/v1/approvals/{approvalId}/cancel", { params: { header: idempotent(), path: { approvalId: id } } })),
    "Cancelled.",
  );
  const all = data?.items ?? [];
  const forMe = all.filter((a) => a.requestedBy !== me?.actor);
  const byMe = all.filter((a) => a.requestedBy === me?.actor);
  const table = (items: Approval[]) => (
      <Table<Approval>
        rowKey="id"
        loading={isLoading || !me}
        dataSource={items}
        pagination={false}
        scroll={{ x: true }}
        columns={[
          { title: "Requested", dataIndex: "requestedAt", render: (at: string) => new Date(at).toLocaleString() },
          { title: "What it does", render: (_, row) => <Typography.Text strong>{describe(row)}</Typography.Text> },
          { title: "Reason", dataIndex: "reason" },
          { title: "By", render: (_, row) => (row.requestedBy === me?.actor ? "you" : (row.requestedByName ?? row.requestedBy)) },
          {
            title: "",
            render: (_, row) => {
              const mine = row.requestedBy === me?.actor;
              const why = mine ? "A second operator must decide your own request" : undefined;
              return (
                <Space>
                  <Tooltip title={why}>
                    <span>
                      <ActionButton<{ note?: string }>
                        label="Approve"
                        title="Approve and carry out"
                        description={describe(row)}
                        disabled={mine || !me}
                        onSubmit={({ note }) => approve.mutateAsync({ id: row.id, note })}
                      >
                        <Form.Item name="note" label="Note">
                          <Input.TextArea rows={2} />
                        </Form.Item>
                      </ActionButton>
                    </span>
                  </Tooltip>
                  <Tooltip title={why}>
                    <span>
                      <ActionButton<{ note: string }>
                        label="Reject"
                        title="Reject"
                        danger
                        disabled={mine || !me}
                        onSubmit={({ note }) => reject.mutateAsync({ id: row.id, note })}
                      >
                        <Form.Item name="note" label="Why" rules={[{ required: true, whitespace: true }]}>
                          <Input.TextArea rows={2} />
                        </Form.Item>
                      </ActionButton>
                    </span>
                  </Tooltip>
                  {mine && (
                    <Popconfirm title="Cancel this request?" onConfirm={() => cancel.mutateAsync(row.id)}>
                      <Button size="small">Cancel</Button>
                    </Popconfirm>
                  )}
                </Space>
              );
            },
          },
        ]}
      />
  );
  return (
    <Space direction="vertical" style={{ width: "100%" }}>
      <Typography.Title level={4}>Approvals</Typography.Title>
      <Tabs
        items={[
          { key: "for-me", label: `Waiting for you (${forMe.length})`, children: table(forMe) },
          { key: "by-me", label: `Requested by you (${byMe.length})`, children: table(byMe) },
        ]}
      />
    </Space>
  );
}
