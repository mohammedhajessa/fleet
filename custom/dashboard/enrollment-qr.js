import React from "react";
import { createRoot } from "react-dom/client";
import { QRCodeSVG } from "qrcode.react";

export function renderQR(container, payload) {
  createRoot(container).render(
    React.createElement(QRCodeSVG, {
      value: payload,
      size: 288,
      marginSize: 4,
      fgColor: "#151922",
      bgColor: "#ffffff",
      title: "Fleet DPC provisioning QR code",
    })
  );
}
