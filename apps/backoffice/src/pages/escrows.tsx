import { useQuery } from "@tanstack/react-query";
import { Input, Select, Space, Table, Tag, Typography } from "antd";
import { useSearchParams } from "react-router";
import { type Schemas, api, birr, unwrap } from "../api/client";
import { EscrowLink } from "../components/escrows";

const STATES = [
  "DRAFT",
  "AWAITING_DEPOSIT",
  "DEPOSIT_REVIEW",
  "FUNDED",
  "DELIVERED",
  "DISPUTED",
  "RELEASE_PENDING",
  "PAYOUT_IN_FLIGHT",
  "PAYOUT_UNKNOWN",
  "RELEASED",
  "REFUND_PENDING",
  "REFUND_IN_FLIGHT",
  "REFUND_UNKNOWN",
  "REFUNDED",
  "CANCELLED",
  "EXPIRED",
];

const number = (destination?: string) => destination?.replace(/^telebirr:/, "") ?? "";

/** Every escrow, newest first, found by reference, id, Telebirr number, transaction number or description. */
export function Escrows() {
  const [params, setParams] = useSearchParams();
  const q = params.get("q") ?? "";
  const states = params.getAll("state");
  const { data, isFetching } = useQuery({
    queryKey: ["escrows", q, states],
    queryFn: () => unwrap(api.GET("/admin/v1/escrows", { params: { query: { q: q || undefined, state: states.length ? states : undefined } } })),
  });
  const update = (next: { q?: string; states?: string[] }) => {
    const search = new URLSearchParams();
    const query = next.q ?? q;
    if (query) search.set("q", query);
    for (const state of next.states ?? states) search.append("state", state);
    setParams(search);
  };
  return (
    <Space direction="vertical" style={{ width: "100%" }}>
      <Typography.Title level={4}>Escrows</Typography.Title>
      <Input.Search
        size="large"
        allowClear
        defaultValue={q}
        placeholder="ESC reference, full ID, Telebirr number, transaction number or a word of the description"
        onSearch={(value) => update({ q: value.trim() })}
        enterButton="Find"
      />
      <Select
        mode="multiple"
        allowClear
        style={{ minWidth: 320 }}
        placeholder="Any state"
        value={states}
        onChange={(value: string[]) => update({ states: value })}
        options={STATES.map((state) => ({ value: state, label: state }))}
      />
      <Table<Schemas["EscrowSummary"]>
        rowKey="escrowId"
        loading={isFetching}
        dataSource={data?.items}
        pagination={false}
        scroll={{ x: true }}
        columns={[
          { title: "Reference", render: (_, row) => <EscrowLink id={row.escrowId} reference={row.reference} /> },
          { title: "Description", dataIndex: "description", ellipsis: true },
          { title: "State", dataIndex: "state", render: (state: string) => <Tag>{state}</Tag> },
          { title: "Amount", dataIndex: "amount", render: birr, align: "right" },
          { title: "Pays out to", dataIndex: "payoutDestination", render: number },
          { title: "Refunds to", dataIndex: "refundDestination", render: number },
        ]}
      />
    </Space>
  );
}
