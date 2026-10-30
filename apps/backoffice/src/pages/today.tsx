import { useQuery } from "@tanstack/react-query";
import { Alert, Button, Card, Col, Empty, List, Progress, Row, Space, Statistic, Tag, Typography } from "antd";
import { Link } from "react-router";
import { api, birr, unwrap } from "../api/client";
import { useOperator } from "../components/actions";
import { describe } from "./approvals";

const when = (at?: string) => (at ? new Date(at).toLocaleString() : "never");
const ago = (at?: string) => {
  if (!at) return "never";
  const seconds = Math.max(0, Math.round((Date.now() - new Date(at).getTime()) / 1000));
  if (seconds < 90) return `${seconds} s ago`;
  if (seconds < 5400) return `${Math.round(seconds / 60)} min ago`;
  return when(at);
};

/** The landing page (docs/REDESIGN.md, K2): whether money can move, and what waits for this operator. */
export function Today() {
  const me = useOperator();
  const refetchInterval = 30_000;
  const overview = useQuery({ queryKey: ["overview"], queryFn: () => unwrap(api.GET("/admin/v1/overview")), refetchInterval });
  const devices = useQuery({ queryKey: ["devices"], queryFn: () => unwrap(api.GET("/admin/v1/devices")), refetchInterval });
  const approvals = useQuery({ queryKey: ["approvals"], queryFn: () => unwrap(api.GET("/admin/v1/approvals")), refetchInterval });
  const o = overview.data;
  const waiting = (approvals.data?.items ?? []).filter((a) => a.requestedBy !== me?.actor);
  const simulated = o?.providers.some((p) => p.simulated);
  const usable = o?.providers.filter((p) => p.available) ?? [];
  const used = o ? Number(BigInt(o.paidOutToday.minor) * 100n / (BigInt(o.dailyPayoutLimit.minor) || 1n)) : 0;
  const queues = o
    ? [
        { label: "Payouts unknown", count: o.queues.payoutsUnknown, to: "/queues/payouts-unknown", urgent: true },
        { label: "Deposit review", count: o.queues.depositReview, to: "/queues/deposit-review" },
        { label: "Disputes", count: o.queues.disputes, to: "/queues/disputes" },
        { label: "Unallocated receipts", count: o.queues.unallocatedReceipts, to: "/queues/unallocated-receipts" },
        { label: "Returns", count: o.queues.returns, to: "/queues/returns" },
      ]
    : [];
  return (
    <Space direction="vertical" size="large" style={{ width: "100%" }}>
      <Space align="baseline" style={{ justifyContent: "space-between", width: "100%" }} wrap>
        <Typography.Title level={3} style={{ margin: 0 }}>
          Today
        </Typography.Title>
        <Typography.Text type="secondary">Refreshes every 30 s</Typography.Text>
      </Space>

      {simulated && (
        <Alert
          type="warning"
          showIcon
          message="Payouts are simulated on this server"
          description="A simulated payout reports success and moves no money. Turn the simulator off before testing real payouts."
        />
      )}

      <Row gutter={[16, 16]}>
        <Col xs={24} md={12} xl={6}>
          <Card loading={!o} size="small" title="Payouts">
            {o && (
              <Space direction="vertical" size={4}>
                {o.payoutsPaused ? <Tag color="red">Paused</Tag> : usable.length ? <Tag color="green">Running</Tag> : <Tag color="orange">Waiting: no provider available</Tag>}
                {o.providers.map((p) => (
                  <Typography.Text key={p.name} type={p.available ? undefined : "secondary"}>
                    {p.name} {p.simulated && <Tag color="gold">simulated</Tag>} {p.available ? "· available" : "· not available"}
                  </Typography.Text>
                ))}
                {o.providers.length === 0 && <Typography.Text type="secondary">No payout provider runs here.</Typography.Text>}
              </Space>
            )}
          </Card>
        </Col>
        <Col xs={24} md={12} xl={6}>
          <Card loading={devices.isLoading} size="small" title="Payment phones" extra={<Link to="/devices">Open</Link>}>
            {(devices.data?.items ?? []).map((d) => (
              <Space key={d.id} direction="vertical" size={2}>
                <Typography.Text strong>{d.label}</Typography.Text>
                <Space wrap size={4}>
                  <Tag color={d.status === "ACTIVE" ? "green" : "red"}>{d.status}</Tag>
                  {d.assignedWallet ? <Tag>wallet {d.assignedWallet}</Tag> : <Tag color="orange">not assigned</Tag>}
                  {!d.ticketValid && <Tag color="red">no ticket</Tag>}
                </Space>
                <Typography.Text type="secondary">Polled {ago(d.lastPollAt)}</Typography.Text>
              </Space>
            ))}
            {devices.data?.items.length === 0 && <Typography.Text type="secondary">No phone enrolled.</Typography.Text>}
          </Card>
        </Col>
        <Col xs={24} md={12} xl={6}>
          <Card loading={!o} size="small" title="Wallets">
            {o?.wallets.map((w) => (
              <Space key={w.wallet} direction="vertical" size={2}>
                <Typography.Text type="secondary">
                  {w.wallet}
                  {w.number ? ` · ${w.number}` : ""}
                </Typography.Text>
                <Statistic value={w.balance ? birr(w.balance) : "unknown"} suffix={w.balance ? "ETB" : undefined} valueStyle={{ fontSize: 20 }} />
                {w.reconciliation && (
                  <Typography.Text type={w.reconciliation.status === "MATCHED" ? "success" : w.reconciliation.status === "SURPLUS" ? "warning" : "danger"}>
                    {w.reconciliation.status}
                    {w.reconciliation.difference && w.reconciliation.status !== "MATCHED" ? ` by ${birr(w.reconciliation.difference)} ETB` : ""} ·{" "}
                    {ago(w.reconciliation.at)}
                  </Typography.Text>
                )}
              </Space>
            ))}
            {o?.wallets.length === 0 && <Typography.Text type="secondary">No wallet configured.</Typography.Text>}
          </Card>
        </Col>
        <Col xs={24} md={12} xl={6}>
          <Card loading={!o} size="small" title="Paid out today">
            {o && (
              <Space direction="vertical" size={4} style={{ width: "100%" }}>
                <Statistic value={birr(o.paidOutToday)} suffix={`of ${birr(o.dailyPayoutLimit)} ETB`} valueStyle={{ fontSize: 20 }} />
                <Progress percent={Math.min(100, used)} showInfo={false} status={used >= 90 ? "exception" : "normal"} />
              </Space>
            )}
          </Card>
        </Col>
      </Row>

      <Card title={`Needs you`} size="small">
        <List
          loading={approvals.isLoading || !o}
          locale={{ emptyText: <Empty description="Nothing waits for you" /> }}
          dataSource={[
            ...waiting.map((a) => ({
              key: a.id,
              tag: <Tag color="blue">Approval</Tag>,
              title: describe(a),
              detail: `Requested by ${a.requestedByName ?? a.requestedBy} · ${when(a.requestedAt)} · "${a.reason}"`,
              to: "/approvals",
              action: "Review",
            })),
            ...queues
              .filter((q) => q.count > 0)
              .map((q) => ({
                key: q.to,
                tag: <Tag color={q.urgent ? "red" : "orange"}>{q.label}</Tag>,
                title: `${q.count} waiting`,
                detail: "",
                to: q.to,
                action: "Open",
              })),
            ...(o && o.openAlerts > 0
              ? [{ key: "alerts", tag: <Tag color="red">Alerts</Tag>, title: `${o.openAlerts} open`, detail: "", to: "/alerts", action: "Open" }]
              : []),
          ]}
          renderItem={(item) => (
            <List.Item extra={<Link to={item.to}><Button type={item.action === "Review" ? "primary" : "default"}>{item.action}</Button></Link>}>
              <List.Item.Meta avatar={item.tag} title={item.title} description={item.detail || undefined} />
            </List.Item>
          )}
        />
      </Card>
    </Space>
  );
}
