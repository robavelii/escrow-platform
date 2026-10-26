import { useQuery } from "@tanstack/react-query";
import { Card, Form, Input, InputNumber, Space, Table, Tag, Typography } from "antd";
import { type Schemas, api, idempotent, birr, unwrap } from "../api/client";
import { ActionButton, ReasonField, useAction, useRequestApproval } from "../components/actions";

/**
 * Kill switches and limits. Making a flag safe (e.g. pausing payouts) is one operator, at once; moving it back and
 * changing a limit are requests a second operator approves.
 */
export function Controls() {
  const { data, isLoading } = useQuery({ queryKey: ["controls"], queryFn: () => unwrap(api.GET("/admin/v1/controls")) });
  const makeSafe = useAction(
    ({ key, reason }: { key: string; reason: string }) =>
      unwrap(api.POST("/admin/v1/controls/flags/{key}/make-safe", { params: { header: idempotent(), path: { key } }, body: { reason } })),
    "Done.",
  );
  const setFlag = useRequestApproval("SET_FLAG");
  const setLimit = useRequestApproval("SET_LIMIT");
  const lowerLimit = useAction(
    ({ name, centimes, reason }: { name: string; centimes: number; reason: string }) =>
      unwrap(
        api.POST("/admin/v1/controls/limits/{name}/lower", {
          params: { header: idempotent(), path: { name: name as never } },
          body: { value: { minor: String(centimes), currency: "ETB" }, reason },
        }),
      ),
    "Lowered.",
  );
  return (
    <Space direction="vertical" style={{ width: "100%" }} size="large">
      <Typography.Title level={4}>Controls</Typography.Title>
      <Card title="Flags">
        <Table<Schemas["Controls"]["flags"][number]>
          rowKey="key"
          loading={isLoading}
          dataSource={data?.flags}
          pagination={false}
          columns={[
            { title: "Flag", dataIndex: "key" },
            {
              title: "State",
              render: (_, flag) =>
                flag.enabled === flag.safeValue ? <Tag color="orange">safe: {String(flag.enabled)}</Tag> : <Tag color="green">{String(flag.enabled)}</Tag>,
            },
            {
              title: "",
              render: (_, flag) =>
                flag.enabled === flag.safeValue ? (
                  <ActionButton<{ reason: string }>
                    label={`Request ${flag.key} = ${String(!flag.safeValue)}`}
                    title={`Set ${flag.key} to ${String(!flag.safeValue)}`}
                    description="A second operator must approve."
                    onSubmit={({ reason }) => setFlag.mutateAsync({ payload: { key: flag.key, enabled: !flag.safeValue }, reason })}
                  >
                    <ReasonField />
                  </ActionButton>
                ) : (
                  <ActionButton<{ reason: string }>
                    label="Make safe now"
                    title={`Set ${flag.key} to ${String(flag.safeValue)} now`}
                    description="Takes effect at once. Undoing it needs a second operator."
                    danger
                    onSubmit={({ reason }) => makeSafe.mutateAsync({ key: flag.key, reason })}
                  >
                    <ReasonField />
                  </ActionButton>
                ),
            },
          ]}
        />
      </Card>
      <Card title="Limits">
        <Table<Schemas["Controls"]["limits"][number]>
          rowKey="name"
          loading={isLoading}
          dataSource={data?.limits}
          pagination={false}
          columns={[
            { title: "Limit", dataIndex: "name" },
            { title: "Value", dataIndex: "value", render: birr },
            {
              title: "",
              render: (_, limit) => (
                <Space>
                  <ActionButton<{ birr: number; reason: string }>
                    label="Lower now"
                    title={`Lower ${limit.name}`}
                    description="One operator may lower a limit at once: a lower limit only holds money back. Raising it again needs a second operator."
                    onSubmit={({ birr: value, reason }) => lowerLimit.mutateAsync({ name: limit.name, centimes: Math.round(value * 100), reason })}
                  >
                    <Form.Item name="birr" label="New value (ETB), below the current one" rules={[{ required: true }]}>
                      <InputNumber min={0.01} max={Number(limit.value.minor) / 100 - 0.01} step={1} precision={2} style={{ width: "100%" }} />
                    </Form.Item>
                    <ReasonField />
                  </ActionButton>
                  <ActionButton<{ birr: number; reason: string }>
                    label="Request change"
                    title={`Change ${limit.name}`}
                    description="A second operator must approve."
                    onSubmit={({ birr: value, reason }) =>
                      setLimit.mutateAsync({ payload: { name: limit.name, value: Math.round(value * 100) }, reason })
                    }
                  >
                    <Form.Item name="birr" label="New value (ETB)" rules={[{ required: true }]}>
                      <InputNumber min={0.01} step={100} precision={2} style={{ width: "100%" }} />
                    </Form.Item>
                    <ReasonField />
                  </ActionButton>
                </Space>
              ),
            },
          ]}
        />
      </Card>
    </Space>
  );
}

export function Alerts() {
  const { data, isLoading } = useQuery({ queryKey: ["alerts"], queryFn: () => unwrap(api.GET("/admin/v1/alerts")) });
  const acknowledge = useAction(
    ({ id, note }: { id: string; note: string }) =>
      unwrap(api.POST("/admin/v1/alerts/{alertId}/acknowledge", { params: { header: idempotent(), path: { alertId: id } }, body: { note } })),
    "Acknowledged.",
  );
  return (
    <Space direction="vertical" style={{ width: "100%" }}>
      <Typography.Title level={4}>Alerts</Typography.Title>
      <Table<Schemas["Alert"]>
        rowKey="id"
        loading={isLoading}
        dataSource={data?.items}
        pagination={false}
        columns={[
          {
            title: "Severity",
            dataIndex: "severity",
            render: (severity: string) => <Tag color={severity === "CRITICAL" ? "red" : "orange"}>{severity}</Tag>,
          },
          { title: "Kind", dataIndex: "kind" },
          { title: "Message", dataIndex: "message" },
          { title: "Seen", dataIndex: "occurrences" },
          { title: "Raised", dataIndex: "raisedAt", render: (at: string) => new Date(at).toLocaleString() },
          {
            title: "",
            render: (_, alert) => (
              <ActionButton<{ note: string }>
                label="Acknowledge"
                title="Acknowledge"
                onSubmit={({ note }) => acknowledge.mutateAsync({ id: alert.id, note })}
              >
                <Form.Item name="note" label="What was done" rules={[{ required: true, whitespace: true }]}>
                  <Input.TextArea rows={2} />
                </Form.Item>
              </ActionButton>
            ),
          },
        ]}
      />
    </Space>
  );
}
