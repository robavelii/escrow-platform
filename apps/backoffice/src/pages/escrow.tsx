import { useQuery } from "@tanstack/react-query";
import { Alert, Card, Descriptions, Form, Radio, Space, Table, Tabs, Tag, Typography } from "antd";
import { useParams } from "react-router";
import { type Schemas, api, idempotent, birr, unwrap } from "../api/client";
import { ActionButton, ReasonField, problemText, useAction, useRequestApproval } from "../components/actions";

const when = (at?: string) => (at ? new Date(at).toLocaleString() : "");

/** One escrow in full: parties, claims, payouts, history and ledger, read-only, with the actions its state allows. */
export function EscrowPage() {
  const { escrowId = "" } = useParams();
  const detail = useQuery({
    queryKey: ["escrow", escrowId],
    queryFn: () => unwrap(api.GET("/admin/v1/escrows/{escrowId}", { params: { path: { escrowId } } })),
  });
  const ledger = useQuery({
    queryKey: ["escrow", escrowId, "ledger"],
    queryFn: () => unwrap(api.GET("/admin/v1/escrows/{escrowId}/ledger", { params: { path: { escrowId } } })),
  });
  const resolve = useRequestApproval("RESOLVE_DISPUTE");
  const reject = useAction(
    ({ reason }: { reason: string }) =>
      unwrap(api.POST("/admin/v1/escrows/{escrowId}/reject-deposit", { params: { header: idempotent(), path: { escrowId } }, body: { reason } })),
    "Deposit rejected; the escrow is cancelled.",
  );

  if (detail.error) return <Alert type="error" message={problemText(detail.error)} />;
  const escrow = detail.data;
  const summary = escrow?.summary;
  return (
    <Space direction="vertical" style={{ width: "100%" }} size="large">
      <Space align="center" wrap>
        <Typography.Title level={4} style={{ margin: 0 }}>
          {summary?.reference ?? "Escrow"}
        </Typography.Title>
        <Typography.Text type="secondary" copyable>
          {escrowId}
        </Typography.Text>
        {summary && <Tag color="blue">{summary.state}</Tag>}
        {summary?.state === "DISPUTED" && (
          <ActionButton<{ outcome: "RELEASE" | "REFUND"; reason: string }>
            label="Resolve dispute"
            title="Resolve the dispute"
            description="A second operator must approve. The reason is recorded with the resolution."
            onSubmit={({ outcome, reason }) => resolve.mutateAsync({ payload: { escrowId, outcome }, reason })}
          >
            <Form.Item name="outcome" label="Outcome" rules={[{ required: true }]}>
              <Radio.Group>
                <Radio value="RELEASE">Release to the seller</Radio>
                <Radio value="REFUND">Refund the buyer</Radio>
              </Radio.Group>
            </Form.Item>
            <ReasonField />
          </ActionButton>
        )}
        {summary?.state === "DEPOSIT_REVIEW" && (
          <ActionButton<{ reason: string }>
            label="Reject deposit"
            title="Reject the deposit"
            description="The escrow is cancelled. Money that arrived stays in the unallocated queue until it is returned."
            danger
            onSubmit={reject.mutateAsync}
          >
            <ReasonField />
          </ActionButton>
        )}
      </Space>
      <Card loading={detail.isLoading}>
        {summary && (
          <Descriptions column={{ xs: 1, md: 2 }} size="small">
            <Descriptions.Item label="Description">{summary.description}</Descriptions.Item>
            <Descriptions.Item label="Amount">{birr(summary.amount)}</Descriptions.Item>
            <Descriptions.Item label="Deposit">{birr(summary.deposit)}</Descriptions.Item>
            <Descriptions.Item label="Buyer">{escrow?.buyerName ?? summary.buyerId}</Descriptions.Item>
            <Descriptions.Item label="Seller">{escrow?.sellerName ?? summary.sellerId}</Descriptions.Item>
            <Descriptions.Item label="Pays out to">{escrow?.payoutDestination}</Descriptions.Item>
            <Descriptions.Item label="Refunds to">{escrow?.refundDestination}</Descriptions.Item>
          </Descriptions>
        )}
      </Card>
      <Tabs
        items={[
          {
            key: "history",
            label: "History",
            children: (
              <Table<Schemas["AuditEvent"]>
                rowKey="seq"
                size="small"
                pagination={false}
                dataSource={escrow?.history}
                columns={[
                  { title: "#", dataIndex: "seq", width: 60 },
                  { title: "When", dataIndex: "at", render: when },
                  { title: "Action", dataIndex: "action" },
                  { title: "By", render: (_, row) => row.actorName ?? row.actor },
                  { title: "Details", dataIndex: "after", ellipsis: true },
                ]}
              />
            ),
          },
          {
            key: "claims",
            label: `Deposit claims (${escrow?.claims.length ?? 0})`,
            children: (
              <Table
                rowKey="id"
                size="small"
                pagination={false}
                dataSource={escrow?.claims}
                columns={[
                  { title: "Reference", dataIndex: "reference" },
                  { title: "Status", dataIndex: "status" },
                  { title: "Decision", dataIndex: "decision" },
                ]}
              />
            ),
          },
          {
            key: "payouts",
            label: `Payouts (${escrow?.payouts.length ?? 0})`,
            children: (
              <Table
                rowKey="intentId"
                size="small"
                pagination={false}
                dataSource={escrow?.payouts}
                columns={[
                  { title: "Kind", dataIndex: "kind" },
                  { title: "Amount", dataIndex: "amount", render: birr },
                  { title: "To", dataIndex: "destination" },
                  {
                    title: "How",
                    dataIndex: "provider",
                    render: (provider?: string) => (provider === "simulated" ? <Tag color="gold">simulated: no money moved</Tag> : provider),
                  },
                  { title: "Status", dataIndex: "status" },
                  { title: "Provider reference", dataIndex: "providerReference" },
                  { title: "Submitted", dataIndex: "submittedAt", render: when },
                  { title: "Completed", dataIndex: "completedAt", render: when },
                ]}
              />
            ),
          },
          {
            key: "ledger",
            label: "Ledger",
            children: (
              <Table<Schemas["LedgerEntries"]["items"][number]>
                rowKey={(row) => `${row.at}-${row.account}-${row.side}-${row.amount.minor}`}
                size="small"
                pagination={false}
                loading={ledger.isLoading}
                dataSource={ledger.data?.items}
                columns={[
                  { title: "When", dataIndex: "at", render: when },
                  { title: "Kind", dataIndex: "kind" },
                  { title: "Account", dataIndex: "account" },
                  { title: "Debit", render: (_, row) => (row.side === "DEBIT" ? birr(row.amount) : "") },
                  { title: "Credit", render: (_, row) => (row.side === "CREDIT" ? birr(row.amount) : "") },
                ]}
              />
            ),
          },
        ]}
      />
    </Space>
  );
}
