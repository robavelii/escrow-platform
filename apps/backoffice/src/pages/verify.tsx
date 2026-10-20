import { Alert, Button, Card, Descriptions, Form, Input, Space, Tag, Typography } from "antd";
import { useState } from "react";
import { Link } from "react-router";
import { type Schemas, api, idempotent, birr, unwrap } from "../api/client";
import { useAction } from "../components/actions";

const REFERENCE = /^[A-Z0-9]{6,40}$/;

/**
 * A Telebirr transaction on Verify.ET, next to what our ledger recorded for it. Each lookup uses a Verify.ET credit and
 * is audited; it decides nothing.
 */
export function VerifyEt() {
  const [result, setResult] = useState<{ reference: string; lookup: Schemas["ReceiptLookup"] }>();
  const lookUp = useAction(
    async ({ reference }: { reference: string }) => {
      const lookup = await unwrap(api.POST("/admin/v1/verify-et/lookups", { params: { header: idempotent() }, body: { reference } }));
      setResult({ reference, lookup });
    },
    "Looked up.",
  );
  const poll = useAction(
    async () => {
      if (!result?.lookup.requestId) return;
      const lookup = await unwrap(
        api.POST("/admin/v1/verify-et/lookups/{lookupId}/poll", {
          params: { header: idempotent(), path: { lookupId: result.lookup.lookupId } },
          body: { reference: result.reference, requestId: result.lookup.requestId },
        }),
      );
      setResult({ reference: result.reference, lookup });
    },
    "Asked again.",
  );
  const lookup = result?.lookup;
  return (
    <Space direction="vertical" style={{ width: "100%" }} size="large">
      <Typography.Title level={4}>Verify.ET lookup</Typography.Title>
      <Form
        layout="inline"
        onFinish={(values: { reference: string }) => lookUp.mutate({ reference: values.reference.trim().toUpperCase() })}
      >
        <Form.Item
          name="reference"
          rules={[{ required: true, transform: (v: string) => v?.trim().toUpperCase(), pattern: REFERENCE, message: "6 to 40 letters and digits" }]}
        >
          <Input placeholder="Telebirr transaction ID" style={{ width: 280 }} />
        </Form.Item>
        <Button type="primary" htmlType="submit" loading={lookUp.isPending}>
          Look up
        </Button>
      </Form>
      {lookup && (
        <Card
          title={
            <Space>
              {result.reference}
              <Tag color={lookup.status === "VERIFIED" ? "green" : lookup.status === "QUEUED" ? "blue" : "red"}>{lookup.status}</Tag>
            </Space>
          }
          extra={
            lookup.status === "QUEUED" && (
              <Button onClick={() => poll.mutate(undefined)} loading={poll.isPending}>
                Ask again{lookup.pollAfterSeconds ? ` (after ${lookup.pollAfterSeconds}s)` : ""}
              </Button>
            )
          }
        >
          {lookup.reason && <Alert type="warning" message={lookup.reason} style={{ marginBottom: 16 }} />}
          {lookup.receipt && (
            <Descriptions title="Telebirr receipt" column={{ xs: 1, md: 2 }} size="small">
              <Descriptions.Item label="Amount">{birr(lookup.receipt.amount)}</Descriptions.Item>
              <Descriptions.Item label="Time">{new Date(lookup.receipt.transactionTime).toLocaleString()}</Descriptions.Item>
              <Descriptions.Item label="Receiver">
                {lookup.receipt.receiverName} {lookup.receipt.receiverAccount}
              </Descriptions.Item>
              <Descriptions.Item label="Receiver is ours">{String(lookup.receipt.receiverMatched ?? "unknown")}</Descriptions.Item>
              <Descriptions.Item label="Sender">{lookup.receipt.senderName}</Descriptions.Item>
              <Descriptions.Item label="First confirmation">{String(lookup.receipt.firstConfirmation ?? "unknown")}</Descriptions.Item>
            </Descriptions>
          )}
          <Descriptions title="Our ledger" column={{ xs: 1, md: 2 }} size="small" style={{ marginTop: 16 }}>
            {lookup.recorded ? (
              <>
                <Descriptions.Item label="Recorded">{birr(lookup.recorded.amount)} by {lookup.recorded.recordedBy}</Descriptions.Item>
                <Descriptions.Item label="Wallet">{lookup.recorded.wallet}</Descriptions.Item>
                <Descriptions.Item label="Allocation">
                  {lookup.recorded.escrowId ? (
                    <Link to={`/escrows/${lookup.recorded.escrowId}`}>escrow {lookup.recorded.escrowId.slice(0, 8)}</Link>
                  ) : (
                    lookup.recorded.allocation
                  )}
                </Descriptions.Item>
              </>
            ) : (
              <Descriptions.Item label="Recorded">not recorded</Descriptions.Item>
            )}
          </Descriptions>
        </Card>
      )}
    </Space>
  );
}
