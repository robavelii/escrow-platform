import { useQuery } from "@tanstack/react-query";
import { Form, Input, Space, Table, Tag, Typography } from "antd";
import { type Schemas, api, birr, unwrap } from "../api/client";
import { ActionButton, ReasonField, useRequestApproval } from "../components/actions";
import { EscrowLink, escrowIdOf } from "../components/escrows";

const REFERENCE = /^[A-Z0-9]{6,40}$/;
const TELEBIRR_NUMBER = /^(09\d{8}|2519\d{8})$/;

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
          { title: "Escrow", render: (_, row) => <EscrowLink id={row.escrowId} reference={row.escrowReference} /> },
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
          { title: "Escrow", render: (_, row) => <EscrowLink id={row.escrowId} reference={row.reference} /> },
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
  const giveBack = useRequestApproval("RETURN_RECEIPT");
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
          onSubmit={async ({ transactionId, amount, evidence, escrowId, reason }) =>
            record.mutateAsync({
              payload: {
                transactionId: transactionId.trim(),
                amount: amount.trim(),
                evidence,
                ...(escrowId?.trim() ? { escrowId: await escrowIdOf(escrowId) } : {}),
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
          <Form.Item name="escrowId" label="Fund escrow (optional)" extra="Its reference (ESC-…) or full ID: an escrow waiting for, or in review of, this deposit.">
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
              <Space>
                <ActionButton<{ escrowId: string; reason: string }>
                  label="Allocate"
                  title={`Allocate ${row.transactionId}`}
                  description="It must be the escrow's deposit, or the unique device amount that escrow was given."
                  onSubmit={async ({ escrowId, reason }) =>
                    allocate.mutateAsync({ payload: { transactionId: row.transactionId, escrowId: await escrowIdOf(escrowId) }, reason })
                  }
                >
                  <Form.Item name="escrowId" label="Escrow" extra="Its reference (ESC-…, shown to both customers on the deal) or full ID." rules={[{ required: true, whitespace: true }]}>
                    <Input />
                  </Form.Item>
                  <ReasonField />
                </ActionButton>
                <ActionButton<{ destination: string; evidence: string; reason: string }>
                  label="Return"
                  title={`Return ${birr(row.amount)} (${row.transactionId}) to its payer`}
                  description="Paid back whole from the wallet it came into, by the payment phone. The credit SMS hides the sender's number: take it from the payer and check it against the evidence."
                  danger
                  onSubmit={({ destination, evidence, reason }) =>
                    giveBack.mutateAsync({ payload: { transactionId: row.transactionId, destination: destination.trim(), evidence }, reason })
                  }
                >
                  <Form.Item name="destination" label="Payer's Telebirr number" rules={[{ required: true, pattern: TELEBIRR_NUMBER, message: "09… or 2519…" }]}>
                    <Input />
                  </Form.Item>
                  <Form.Item name="evidence" label="Evidence it is the payer's" rules={[{ required: true, whitespace: true }]}>
                    <Input.TextArea rows={2} placeholder="e.g. the payer's Telebirr receipt for this transaction" />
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

/**
 * Unallocated receipts being returned to their payer, or returned. One that is UNKNOWN is settled on the UNKNOWN payouts
 * page's terms, with evidence and a second operator; one that FAILED is back among the unallocated receipts.
 */
export function Returns() {
  const { data, isLoading } = useQuery({
    queryKey: ["queues", "returns"],
    queryFn: () => unwrap(api.GET("/admin/v1/queues/returns")),
  });
  const paid = useRequestApproval("PAYOUT_EXECUTED");
  const notPaid = useRequestApproval("PAYOUT_NOT_EXECUTED");
  return (
    <Space direction="vertical" style={{ width: "100%" }}>
      <Typography.Title level={4}>Returns</Typography.Title>
      <Table<Schemas["ReturnList"]["items"][number]>
        rowKey="intentId"
        loading={isLoading}
        dataSource={data?.items}
        pagination={false}
        columns={[
          { title: "Receipt", dataIndex: "transactionId" },
          { title: "Amount", dataIndex: "amount", render: birr },
          { title: "To", dataIndex: "destination" },
          { title: "Status", dataIndex: "status", render: (status: string) => <Tag color={status === "UNKNOWN" ? "red" : undefined}>{status}</Tag> },
          { title: "Reference", dataIndex: "providerReference" },
          { title: "Requested", dataIndex: "createdAt", render: when },
          {
            title: "",
            render: (_, row) =>
              row.status === "UNKNOWN" && (
                <Space>
                  <ActionButton<{ providerReference: string; evidence: string; reason: string }>
                    label="Paid"
                    title="The return was made"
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
                      <Input.TextArea rows={2} />
                    </Form.Item>
                    <ReasonField />
                  </ActionButton>
                  <ActionButton<{ evidence: string; reason: string }>
                    label="Not paid"
                    title="The return was not made"
                    description="The receipt goes back to the unallocated queue."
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
