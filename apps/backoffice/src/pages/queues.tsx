import { useQuery } from "@tanstack/react-query";
import { Form, Input, Space, Table, Tag, Typography } from "antd";
import { Link } from "react-router";
import { type Schemas, api, birr, unwrap } from "../api/client";
import { ActionButton, ReasonField, useRequestApproval } from "../components/actions";

const REFERENCE = /^[A-Z0-9]{6,40}$/;

const when = (at?: string) => (at ? new Date(at).toLocaleString() : "");

/** Payouts we lost track of. Never retried: an operator settles each one, with evidence and a second operator. */
export function UnknownPayouts() {
  const { data, isLoading } = useQuery({
    queryKey: ["queues", "payouts-unknown"],
    queryFn: () => unwrap(api.GET("/admin/v1/queues/payouts-unknown")),
  });
  const paid = useRequestApproval("PAYOUT_EXECUTED");
  const notPaid = useRequestApproval("PAYOUT_NOT_EXECUTED");
  return (
    <Space direction="vertical" style={{ width: "100%" }}>
      <Typography.Title level={4}>UNKNOWN payouts</Typography.Title>
      <Typography.Paragraph type="secondary">
        Check the provider&apos;s records first (Verify.ET lookup). Marking one paid or not paid needs a second operator.
      </Typography.Paragraph>
      <Table<Schemas["PayoutList"]["items"][number]>
        rowKey="intentId"
        loading={isLoading}
        dataSource={data?.items}
        pagination={false}
        columns={[
          { title: "Escrow", dataIndex: "escrowId", render: (id: string) => <Link to={`/escrows/${id}`}>{id.slice(0, 8)}</Link> },
          { title: "Kind", dataIndex: "kind", render: (kind: string) => <Tag>{kind}</Tag> },
          { title: "Amount", dataIndex: "amount", render: birr },
          { title: "Provider", dataIndex: "provider" },
          { title: "Reference", dataIndex: "providerReference" },
          { title: "Submitted", dataIndex: "submittedAt", render: when },
          {
            title: "",
            render: (_, row) => (
              <Space>
                <ActionButton<{ providerReference: string; evidence: string; reason: string }>
                  label="Paid"
                  title="The payout was made"
                  onSubmit={({ providerReference, evidence, reason }) =>
                    paid.mutateAsync({ payload: { intentId: row.intentId, providerReference, evidence }, reason })
                  }
                >
                  <Form.Item
                    name="providerReference"
                    label="Telebirr transaction ID"
                    initialValue={row.providerReference}
                    rules={[{ required: true, pattern: REFERENCE, message: "6 to 40 upper-case letters and digits" }]}
                  >
                    <Input />
                  </Form.Item>
                  <Form.Item name="evidence" label="Evidence" rules={[{ required: true, whitespace: true }]}>
                    <Input.TextArea rows={2} placeholder="e.g. Verify.ET receipt, wallet history 09:00–12:00" />
                  </Form.Item>
                  <ReasonField />
                </ActionButton>
                <ActionButton<{ evidence: string; reason: string }>
                  label="Not paid"
                  title="The payout was not made"
                  description="The escrow returns to pending and will be paid again."
                  danger
                  onSubmit={({ evidence, reason }) => notPaid.mutateAsync({ payload: { intentId: row.intentId, evidence }, reason })}
                >
                  <Form.Item name="evidence" label="Evidence of non-execution" rules={[{ required: true, whitespace: true }]}>
                    <Input.TextArea rows={2} />
                  </Form.Item>
                  <ReasonField />
                </ActionButton>
              </Space>
            ),
          },
        ]}
      />
    </Space>
  );
}

function EscrowQueue({ queue, title, hint }: { queue: "deposit-review" | "disputes"; title: string; hint: string }) {
  const { data, isLoading } = useQuery({
    queryKey: ["queues", queue],
    queryFn: () =>
      queue === "disputes"
        ? unwrap(api.GET("/admin/v1/queues/disputes"))
        : unwrap(api.GET("/admin/v1/queues/deposit-review")),
  });
  return (
    <Space direction="vertical" style={{ width: "100%" }}>
      <Typography.Title level={4}>{title}</Typography.Title>
      <Typography.Paragraph type="secondary">{hint}</Typography.Paragraph>
      <Table<Schemas["EscrowSummary"]>
        rowKey="escrowId"
        loading={isLoading}
        dataSource={data?.items}
        pagination={false}
        columns={[
          { title: "Escrow", dataIndex: "escrowId", render: (id: string) => <Link to={`/escrows/${id}`}>{id.slice(0, 8)}</Link> },
          { title: "Description", dataIndex: "description", ellipsis: true },
          { title: "Amount", dataIndex: "amount", render: birr },
          { title: "Deposit", dataIndex: "deposit", render: birr },
          { title: "Buyer", dataIndex: "buyerId", ellipsis: true },
          { title: "Seller", dataIndex: "sellerId", ellipsis: true },
        ]}
      />
    </Space>
  );
}

export const DepositReview = () => (
  <EscrowQueue
    queue="deposit-review"
    title="Deposit review"
    hint="Money arrived that did not fit. Fund the escrow from an unallocated receipt, or reject the deposit."
  />
);

export const Disputes = () => (
  <EscrowQueue queue="disputes" title="Disputes" hint="Resolving a dispute releases or refunds the money, with a second operator." />
);

/** Money in our wallets that funded nothing. Allocating it to the escrow it was meant for needs a second operator. */
export function UnallocatedReceipts() {
  const { data, isLoading } = useQuery({
    queryKey: ["queues", "unallocated-receipts"],
    queryFn: () => unwrap(api.GET("/admin/v1/queues/unallocated-receipts")),
  });
  const allocate = useRequestApproval("ALLOCATE_RECEIPT");
  const record = useRequestApproval("RECORD_RECEIPT");
  return (
    <Space direction="vertical" style={{ width: "100%" }}>
      <Typography.Title level={4}>Unallocated receipts</Typography.Title>
      <Space>
        <Typography.Text type="secondary">
          Money the wallet received that is not listed (a credit no balance check confirmed, a deposit the phone never saw):
        </Typography.Text>
        <ActionButton<{ transactionId: string; amount: string; evidence: string; escrowId?: string; reason: string }>
          label="Record a receipt"
          title="Record money the wallet received"
          description="Only with evidence: the wallet's Telebirr history, or a Verify.ET lookup showing the transfer to our wallet. Wallet reconciliation flags a receipt recorded for money that is not there."
          onSubmit={({ transactionId, amount, evidence, escrowId, reason }) =>
            record.mutateAsync({
              payload: {
                transactionId: transactionId.trim(),
                amount: amount.trim(),
                evidence,
                ...(escrowId?.trim() ? { escrowId: escrowId.trim() } : {}),
              },
              reason,
            })
          }
        >
          <Form.Item name="transactionId" label="Transaction ID" rules={[{ required: true, pattern: REFERENCE, message: "6 to 40 capital letters and digits" }]}>
            <Input />
          </Form.Item>
          <Form.Item name="amount" label="Amount (ETB)" rules={[{ required: true, pattern: /^\d{1,16}(\.\d{1,2})?$/, message: "e.g. 1000.00" }]}>
            <Input />
          </Form.Item>
          <Form.Item name="evidence" label="Evidence" rules={[{ required: true, whitespace: true }]}>
            <Input.TextArea rows={2} />
          </Form.Item>
          <Form.Item name="escrowId" label="Fund escrow (optional)" extra="An escrow in deposit review whose deposit this money is.">
            <Input />
          </Form.Item>
          <ReasonField />
        </ActionButton>
      </Space>
      <Table<Schemas["ReceiptList"]["items"][number]>
        rowKey="transactionId"
        loading={isLoading}
        dataSource={data?.items}
        pagination={false}
        columns={[
          { title: "Transaction", dataIndex: "transactionId" },
          { title: "Wallet", dataIndex: "wallet" },
          { title: "Amount", dataIndex: "amount", render: birr },
          { title: "Recorded by", dataIndex: "recordedBy", render: (by: string) => <Tag>{by}</Tag> },
          { title: "Recorded", dataIndex: "recordedAt", render: when },
          {
            title: "",
            render: (_, row) => (
              <ActionButton<{ escrowId: string; reason: string }>
                label="Allocate"
                title={`Allocate ${row.transactionId}`}
                description="It must be the escrow's deposit, or the unique device amount that escrow was given."
                onSubmit={({ escrowId, reason }) =>
                  allocate.mutateAsync({ payload: { transactionId: row.transactionId, escrowId: escrowId.trim() }, reason })
                }
              >
                <Form.Item name="escrowId" label="Escrow ID" rules={[{ required: true, whitespace: true }]}>
                  <Input />
                </Form.Item>
                <ReasonField />
              </ActionButton>
            ),
          },
        ]}
      />
    </Space>
  );
}
