import { AlertOutlined, AuditOutlined, ControlOutlined, FileSearchOutlined, InboxOutlined, MobileOutlined, SearchOutlined } from "@ant-design/icons";
import { ErrorComponent, ThemedLayout, useNotificationProvider } from "@refinedev/antd";
import { Authenticated, Refine } from "@refinedev/core";
import routerProvider, { CatchAllNavigate, DocumentTitleHandler } from "@refinedev/react-router";
import { App as AntApp, ConfigProvider } from "antd";
import { BrowserRouter, Navigate, Outlet, Route, Routes } from "react-router";
import { authProvider } from "./auth/authProvider";
import { Approvals } from "./pages/approvals";
import { Callback, Login } from "./pages/auth";
import { Alerts, Controls } from "./pages/controls";
import { Devices } from "./pages/devices";
import { EscrowPage } from "./pages/escrow";
import { Escrows } from "./pages/escrows";
import { DepositReview, Disputes, Returns, UnallocatedReceipts, UnknownPayouts } from "./pages/queues";
import { VerifyEt } from "./pages/verify";

/** The menu. Refine resources only name pages here: data goes through the typed admin-api client, not a data provider. */
const resources = [
  { name: "payouts-unknown", list: "/queues/payouts-unknown", meta: { label: "UNKNOWN payouts", icon: <InboxOutlined /> } },
  { name: "deposit-review", list: "/queues/deposit-review", meta: { label: "Deposit review", icon: <InboxOutlined /> } },
  { name: "disputes", list: "/queues/disputes", meta: { label: "Disputes", icon: <InboxOutlined /> } },
  { name: "unallocated-receipts", list: "/queues/unallocated-receipts", meta: { label: "Unallocated receipts", icon: <InboxOutlined /> } },
  { name: "returns", list: "/queues/returns", meta: { label: "Returns", icon: <InboxOutlined /> } },
  { name: "escrows", list: "/escrows", show: "/escrows/:escrowId", meta: { label: "Escrows", icon: <FileSearchOutlined /> } },
  { name: "approvals", list: "/approvals", meta: { label: "Approvals", icon: <AuditOutlined /> } },
  { name: "controls", list: "/controls", meta: { label: "Controls", icon: <ControlOutlined /> } },
  { name: "alerts", list: "/alerts", meta: { label: "Alerts", icon: <AlertOutlined /> } },
  { name: "devices", list: "/devices", meta: { label: "Devices", icon: <MobileOutlined /> } },
  { name: "verify-et", list: "/verify-et", meta: { label: "Verify.ET lookup", icon: <SearchOutlined /> } },
];

export function App() {
  return (
    <BrowserRouter>
      <ConfigProvider>
        <AntApp>
          <Refine
            routerProvider={routerProvider}
            authProvider={authProvider}
            notificationProvider={useNotificationProvider}
            resources={resources}
            options={{ syncWithLocation: true, disableTelemetry: true, title: { text: "Escrow operators" } }}
          >
            <Routes>
              <Route
                element={
                  <Authenticated key="console" fallback={<CatchAllNavigate to="/login" />}>
                    <ThemedLayout>
                      <Outlet />
                    </ThemedLayout>
                  </Authenticated>
                }
              >
                <Route index element={<Navigate to="/queues/payouts-unknown" replace />} />
                <Route path="/queues/payouts-unknown" element={<UnknownPayouts />} />
                <Route path="/queues/deposit-review" element={<DepositReview />} />
                <Route path="/queues/disputes" element={<Disputes />} />
                <Route path="/queues/unallocated-receipts" element={<UnallocatedReceipts />} />
                <Route path="/queues/returns" element={<Returns />} />
                <Route path="/escrows" element={<Escrows />} />
                <Route path="/escrows/:escrowId" element={<EscrowPage />} />
                <Route path="/approvals" element={<Approvals />} />
                <Route path="/controls" element={<Controls />} />
                <Route path="/alerts" element={<Alerts />} />
                <Route path="/devices" element={<Devices />} />
                <Route path="/verify-et" element={<VerifyEt />} />
                <Route path="*" element={<ErrorComponent />} />
              </Route>
              <Route path="/login" element={<Login />} />
              <Route path="/callback" element={<Callback />} />
            </Routes>
            <DocumentTitleHandler />
          </Refine>
        </AntApp>
      </ConfigProvider>
    </BrowserRouter>
  );
}
