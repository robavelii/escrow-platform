import { useQuery } from "@tanstack/react-query";
import { Space, Table, Tag, Typography } from "antd";
import { type Schemas, api, unwrap } from "../api/client";

const when = (at?: string) => (at ? new Date(at).toLocaleString() : "never");

/** The payment phones: attestation, polling, ticket, wallet assignment and whether a command is open. */
export function Devices() {
  const { data, isLoading } = useQuery({ queryKey: ["devices"], queryFn: () => unwrap(api.GET("/admin/v1/devices")) });
  return (
    <Space direction="vertical" style={{ width: "100%" }}>
      <Typography.Title level={4}>Devices</Typography.Title>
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
