import { useQuery } from "@tanstack/react-query";
import { Alert, Button, Space, Table, Tag, Typography } from "antd";
import { useState } from "react";
import { type Schemas, api, idempotent, unwrap } from "../api/client";
import { useAction } from "../components/actions";

const when = (at?: string) => (at ? new Date(at).toLocaleString() : "never");

/** The payment phones: attestation, polling, ticket, wallet assignment and whether a command is open. */
export function Devices() {
  const { data, isLoading } = useQuery({ queryKey: ["devices"], queryFn: () => unwrap(api.GET("/admin/v1/devices")) });
  const [issued, setIssued] = useState<Schemas["EnrolmentCode"] | null>(null);
  const issue = useAction(
    async () => setIssued(await unwrap(api.POST("/admin/v1/devices/enrolment-codes", { params: { header: idempotent() } }))),
    "Enrolment code issued.",
  );
  return (
    <Space direction="vertical" style={{ width: "100%" }}>
      <Typography.Title level={4}>Devices</Typography.Title>
      <Space>
        <Button onClick={() => issue.mutate(undefined)} loading={issue.isPending}>
          Issue enrolment code
        </Button>
        <Typography.Text type="secondary">To enrol a payment phone: type the code into its app.</Typography.Text>
      </Space>
      {issued && (
        <Alert
          type="info"
          closable
          onClose={() => setIssued(null)}
          message={
            <Typography.Text code copyable style={{ fontSize: 20 }}>
              {issued.code}
            </Typography.Text>
          }
          description={`Type it into the payment phone's app. It works once, only for you, until ${when(issued.expiresAt)}. It is not shown again.`}
        />
      )}
      <Table<Schemas["DeviceList"]["items"][number]>
        rowKey="id"
        loading={isLoading}
        dataSource={data?.items}
        pagination={false}
        columns={[
          { title: "Label", dataIndex: "label" },
          {
            title: "Status",
            render: (_, d) =>
              d.status === "ACTIVE" ? <Tag color="green">ACTIVE</Tag> : <Tag color="red">QUARANTINED: {d.quarantineReason}</Tag>,
          },
          { title: "Ticket", dataIndex: "ticketValid", render: (ok: boolean) => (ok ? <Tag color="green">valid</Tag> : <Tag>none</Tag>) },
          { title: "Wallet", dataIndex: "assignedWallet" },
          { title: "Open command", dataIndex: "openCommand", render: (open: boolean) => (open ? <Tag color="orange">yes</Tag> : "no") },
          { title: "Last attested", dataIndex: "lastAttestedAt", render: when },
          { title: "Last poll", dataIndex: "lastPollAt", render: when },
          { title: "Enrolled", dataIndex: "enrolledAt", render: when },
        ]}
      />
    </Space>
  );
}
