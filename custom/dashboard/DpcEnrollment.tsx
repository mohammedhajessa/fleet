import React, { useState } from "react";
import { useQuery } from "react-query";

import EnrollQrCode from "components/AddHostsModal/PlatformWrapper/EnrollQrCode";
import CustomLink from "components/CustomLink";
import InputField from "components/forms/fields/InputField";
import Radio from "components/forms/fields/Radio";
import Spinner from "components/Spinner";
import PATHS from "router/paths";
import sendRequest from "services";

interface IEnrollmentSettings {
  server_url: string;
  apk_url: string;
  apk_sha256: string;
}

const useEnrollmentSettings = () =>
  useQuery<IEnrollmentSettings>(
    ["fleet-dpc-enrollment-settings"],
    () => sendRequest("GET", "/v1/fleet/android_dpc/settings"),
    { retry: false }
  );

export const DpcEnrollmentSettingsLink = () => {
  const { data } = useEnrollmentSettings();
  return data ? (
    <p>
      <CustomLink
        url={PATHS.ADMIN_INTEGRATIONS_MDM_ANDROID}
        text="Fleet DPC enrollment settings"
      />
    </p>
  ) : null;
};

export const DpcEnrollmentSettings = () => {
  const { data, isLoading } = useEnrollmentSettings();
  if (isLoading) return <Spinner />;
  if (!data) return null;

  return (
    <section aria-label="Fleet DPC enrollment settings">
      <h2>Fleet DPC enrollment</h2>
      <p>Enroll Android devices without connecting Google Android Enterprise.</p>
      <InputField
        readOnly
        enableCopy
        name="dpc-server-url"
        label="Fleet DPC server address"
        value={data.server_url}
      />
      <InputField
        readOnly
        enableCopy
        name="dpc-apk-digest"
        label="Published APK SHA-256"
        value={data.apk_sha256}
      />
      <p><a href={data.apk_url}>Download Fleet DPC APK</a></p>
      <p>
        <CustomLink url={PATHS.MANAGE_HOSTS} text="Go to Hosts" /> and select Add
        hosts → Android to generate an enrollment link.
      </p>
    </section>
  );
};

interface IAndroidEnrollmentProps {
  enrollSecret: string;
  googleConfigured: boolean;
  children: React.ReactNode;
}

export const AndroidEnrollment = ({
  enrollSecret,
  googleConfigured,
  children,
}: IAndroidEnrollmentProps) => {
  const { data, isLoading } = useEnrollmentSettings();
  const [google, setGoogle] = useState(false);
  const [managed, setManaged] = useState(false);

  if (isLoading) return <Spinner />;
  if (!data) return <>{children}</>;

  const useGoogle = google && googleConfigured;
  const enrollment = new URL(`${data.server_url}/enroll`);
  enrollment.searchParams.set("enroll_secret", enrollSecret);
  enrollment.searchParams.set("android_provider", useGoogle ? "google" : "fleet_dpc");
  if (managed) enrollment.searchParams.set("fully_managed", "true");

  return (
    <div className="android-panel">
      <form>
        <fieldset className="form-field" aria-label="Android enrollment provider">
          <Radio
            name="androidProvider"
            id="fleetDpc"
            label="Fleet DPC (no Google services)"
            value="fleetDpc"
            checked={!useGoogle}
            onChange={() => setGoogle(false)}
          />
          {googleConfigured && (
            <Radio
              name="androidProvider"
              id="google"
              label="Google Android Enterprise"
              value="google"
              checked={useGoogle}
              onChange={() => setGoogle(true)}
            />
          )}
        </fieldset>
        <fieldset className="form-field" aria-label="Android enrollment type">
          <Radio
            name="enrollmentType"
            id="workProfile"
            label="Personal (BYOD)"
            value="workProfile"
            checked={!managed}
            onChange={() => setManaged(false)}
          />
          <Radio
            name="enrollmentType"
            id="fullyManaged"
            label="Company-owned (fully-managed)"
            value="fullyManaged"
            checked={managed}
            onChange={() => setManaged(true)}
          />
        </fieldset>
        {useGoogle || enrollment.protocol === "https:" ? (
          <>
            <InputField
              label="Share this link with your end users:"
              enableCopy
              readOnly
              inputWrapperClass="android-panel__enroll-link"
              name="enroll-link"
              value={enrollment.href}
            />
            {!managed && <EnrollQrCode url={enrollment.href} />}
          </>
        ) : (
          <p>Fleet DPC enrollment requires a device-reachable HTTPS server address.</p>
        )}
      </form>
    </div>
  );
};
