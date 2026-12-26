package com.hsae.autosdk.testproxy;

/**
 * Simulates HSAE {@code autosdk.jar} AIDL {@code $Stub$Proxy} objects across a foreign package
 * boundary: each interface is {@code public}, while every concrete proxy implementation is
 * package-private ({@code 0x0000}). Calling {@code proxy.getClass().getMethod(...).invoke(proxy)}
 * directly from {@code com.shilapi.niplay.ntda3} fails with {@link IllegalAccessException} under
 * strict JVM/ART checks unless resolved through the public interface.
 */
public final class PackagePrivateAidlProxyFactory {

    private PackagePrivateAidlProxyFactory() {}

    public interface PublicDiagnose {
        PublicDiagnoseSignals getVehicleSignals();
        PublicVehicleNotes getVehicleNotes();
    }

    public interface PublicDiagnoseSignals {
        int getSpeed();
        int getLights();
        int getReverse();
        int getPkb();
        int getProductTypeMcu();
        int getProductTypeBsp();
        int getFlDoor();
        int getFrDoor();
        int getRlDoor();
        int getRrDoor();
        int getBackDoor();
        int getFlTpms();
        int getFrTpms();
        int getRlTpms();
        int getRrTpms();
        int getTurnLight();
        int getMainSeatbelt();
        int getSubSeatbelt();
        int getAcc();
        String getEQpin();
        String getCameraType();
    }

    public interface PublicVehicleNotes {
        int getEcm();
        int getAbsVdc();
        int getMeter();
        int getBcm();
        int getAtcvt();
        int getEps();
        int getUsm();
        int getStrg();
        int getTpms();
        int getVcm();
        int getAvm();
    }

    public interface PublicAir {
        boolean isConnected();
        int getAirPanelType();
        boolean getAcStatus();
        boolean getAutoMode();
        boolean getDual();
        int getLeftTemperature();
        int getRightTemperature();
        int getWindSpeed();
        int getMode();
        boolean getInternalRecycleStatus();
        boolean getOuterCirculation();
        boolean getFrontDefrost();
        boolean getRearDefrost();
        boolean getMaxAc();
        boolean getAirAmplifier();
    }

    public interface PublicVehicleConfig {
        boolean isHasBose();
        int getSpeakerNumbers();
        boolean isHasAVM();
        boolean isHasRVM();
        int getUsbPortNumbers();
        boolean isHasMCAN();
    }

    public interface PublicAutoSettings {
        PublicVehicleConfig getVehicleAllocationEx(int productType);
        int getDayNightModeIndex();
        boolean getPowerState();
        int getBackLightBrightness();
        String getUbootVersion();
    }

    public interface PublicSoc {
        String getVersion(int ordinal);
    }

    public interface PublicReverse {
        boolean getReverseState();
        int getVehicleType();
        int getCameraType();
    }

    public interface PublicVehicle {
        int getSpeed();
        boolean[] getDoorState();
        int[] getSaftBelt();
        int[] getTpmsStatus();
        int getTurnLight();
        int getParkState();
        boolean getIgnState();
        boolean isAccOn();
        boolean getKeyLeaveCarState();
        boolean isSafetyLockEnabled();
        int getVehicleType();
        int getProductTypeMcu();
    }

    public static PublicVehicle newVehicle(int speed, int parkState, boolean accOn, int mcuType) {
        return new PackagePrivateVehicleProxy(speed, parkState, accOn, mcuType);
    }

    public static PublicDiagnose newDiagnose(int speed, int lights, int pkb, int acc, String eqPin, String cameraType) {
        return new PackagePrivateDiagnoseProxy(
            new PackagePrivateDiagnoseSignalsProxy(speed, lights, pkb, acc, eqPin, cameraType, false),
            new PackagePrivateVehicleNotesProxy()
        );
    }

    public static PublicDiagnose newThrowingDiagnose() {
        return new PackagePrivateDiagnoseProxy(
            new PackagePrivateDiagnoseSignalsProxy(0, 1, 1, 1, "3", "", true),
            new PackagePrivateVehicleNotesProxy()
        );
    }

    public static PublicReverse newReverse(boolean reverseState, int vehicleType, int cameraType) {
        return new PackagePrivateReverseProxy(reverseState, vehicleType, cameraType);
    }

    public static PublicAir newAir(boolean connected, boolean amplifierOn, int panelType) {
        return new PackagePrivateAirProxy(connected, amplifierOn, panelType);
    }

    public static PublicAutoSettings newAutoSettings(boolean powerState, int backlight, String ubootVersion) {
        return new PackagePrivateAutoSettingsProxy(powerState, backlight, ubootVersion);
    }

    public static PublicSoc newSoc(String mcuVersion, String cpuSwVersion, String btVersion, String hmiVersion) {
        return new PackagePrivateSocProxy(mcuVersion, cpuSwVersion, btVersion, hmiVersion);
    }

    static final class PackagePrivateVehicleProxy implements PublicVehicle {
        private final int speed;
        private final int parkState;
        private final boolean accOn;
        private final int mcuType;

        PackagePrivateVehicleProxy(int speed, int parkState, boolean accOn, int mcuType) {
            this.speed = speed;
            this.parkState = parkState;
            this.accOn = accOn;
            this.mcuType = mcuType;
        }

        @Override public int getSpeed() { return speed; }
        @Override public boolean[] getDoorState() { return new boolean[5]; }
        @Override public int[] getSaftBelt() { return new int[2]; }
        @Override public int[] getTpmsStatus() { return new int[8]; }
        @Override public int getTurnLight() { return 0; }
        @Override public int getParkState() { return parkState; }
        @Override public boolean getIgnState() { return false; }
        @Override public boolean isAccOn() { return accOn; }
        @Override public boolean getKeyLeaveCarState() { return false; }
        @Override public boolean isSafetyLockEnabled() { return true; }
        @Override public int getVehicleType() { return 0; }
        @Override public int getProductTypeMcu() { return mcuType; }
    }

    static final class PackagePrivateDiagnoseProxy implements PublicDiagnose {
        private final PublicDiagnoseSignals signals;
        private final PublicVehicleNotes notes;

        PackagePrivateDiagnoseProxy(PublicDiagnoseSignals signals, PublicVehicleNotes notes) {
            this.signals = signals;
            this.notes = notes;
        }

        @Override public PublicDiagnoseSignals getVehicleSignals() { return signals; }
        @Override public PublicVehicleNotes getVehicleNotes() { return notes; }
    }

    static final class PackagePrivateDiagnoseSignalsProxy implements PublicDiagnoseSignals {
        private final int speed;
        private final int lights;
        private final int pkb;
        private final int acc;
        private final String eqPin;
        private final String cameraType;
        private final boolean throwOnSpeed;

        PackagePrivateDiagnoseSignalsProxy(
            int speed,
            int lights,
            int pkb,
            int acc,
            String eqPin,
            String cameraType,
            boolean throwOnSpeed
        ) {
            this.speed = speed;
            this.lights = lights;
            this.pkb = pkb;
            this.acc = acc;
            this.eqPin = eqPin;
            this.cameraType = cameraType;
            this.throwOnSpeed = throwOnSpeed;
        }

        @Override public int getSpeed() {
            if (throwOnSpeed) throw new IllegalStateException("diag speed ipc error");
            return speed;
        }
        @Override public int getLights() { return lights; }
        @Override public int getReverse() { return 0; }
        @Override public int getPkb() { return pkb; }
        @Override public int getProductTypeMcu() { return -2; }
        @Override public int getProductTypeBsp() { return 2; }
        @Override public int getFlDoor() { return -1; }
        @Override public int getFrDoor() { return -1; }
        @Override public int getRlDoor() { return -1; }
        @Override public int getRrDoor() { return -1; }
        @Override public int getBackDoor() { return -1; }
        @Override public int getFlTpms() { return -1; }
        @Override public int getFrTpms() { return -1; }
        @Override public int getRlTpms() { return -1; }
        @Override public int getRrTpms() { return -1; }
        @Override public int getTurnLight() { return -1; }
        @Override public int getMainSeatbelt() { return -1; }
        @Override public int getSubSeatbelt() { return -1; }
        @Override public int getAcc() { return acc; }
        @Override public String getEQpin() { return eqPin; }
        @Override public String getCameraType() { return cameraType; }
    }

    static final class PackagePrivateVehicleNotesProxy implements PublicVehicleNotes {
        @Override public int getEcm() { return 0; }
        @Override public int getAbsVdc() { return 0; }
        @Override public int getMeter() { return 0; }
        @Override public int getBcm() { return 0; }
        @Override public int getAtcvt() { return 2; }
        @Override public int getEps() { return 0; }
        @Override public int getUsm() { return 0; }
        @Override public int getStrg() { return 0; }
        @Override public int getTpms() { return 2; }
        @Override public int getVcm() { return 2; }
        @Override public int getAvm() { return 2; }
    }

    static final class PackagePrivateAirProxy implements PublicAir {
        private final boolean connected;
        private final boolean amplifierOn;
        private final int panelType;

        PackagePrivateAirProxy(boolean connected, boolean amplifierOn, int panelType) {
            this.connected = connected;
            this.amplifierOn = amplifierOn;
            this.panelType = panelType;
        }

        @Override public boolean isConnected() { return connected; }
        @Override public int getAirPanelType() { return panelType; }
        @Override public boolean getAcStatus() { return true; }
        @Override public boolean getAutoMode() { return true; }
        @Override public boolean getDual() { return false; }
        @Override public int getLeftTemperature() { return 44; }
        @Override public int getRightTemperature() { return 44; }
        @Override public int getWindSpeed() { return 3; }
        @Override public int getMode() { return 1; }
        @Override public boolean getInternalRecycleStatus() { return true; }
        @Override public boolean getOuterCirculation() { return false; }
        @Override public boolean getFrontDefrost() { return false; }
        @Override public boolean getRearDefrost() { return false; }
        @Override public boolean getMaxAc() { return false; }
        @Override public boolean getAirAmplifier() { return amplifierOn; }
    }

    static final class PackagePrivateVehicleConfigProxy implements PublicVehicleConfig {
        @Override public boolean isHasBose() { return false; }
        @Override public int getSpeakerNumbers() { return 6; }
        @Override public boolean isHasAVM() { return true; }
        @Override public boolean isHasRVM() { return false; }
        @Override public int getUsbPortNumbers() { return 2; }
        @Override public boolean isHasMCAN() { return false; }
    }

    static final class PackagePrivateAutoSettingsProxy implements PublicAutoSettings {
        private final boolean powerState;
        private final int backlight;
        private final String ubootVersion;

        PackagePrivateAutoSettingsProxy(boolean powerState, int backlight, String ubootVersion) {
            this.powerState = powerState;
            this.backlight = backlight;
            this.ubootVersion = ubootVersion;
        }

        @Override public PublicVehicleConfig getVehicleAllocationEx(int productType) {
            return new PackagePrivateVehicleConfigProxy();
        }
        @Override public int getDayNightModeIndex() { return 2; }
        @Override public boolean getPowerState() { return powerState; }
        @Override public int getBackLightBrightness() { return backlight; }
        @Override public String getUbootVersion() { return ubootVersion; }
    }

    static final class PackagePrivateSocProxy implements PublicSoc {
        private final String mcuVersion;
        private final String cpuSwVersion;
        private final String btVersion;
        private final String hmiVersion;

        PackagePrivateSocProxy(String mcuVersion, String cpuSwVersion, String btVersion, String hmiVersion) {
            this.mcuVersion = mcuVersion;
            this.cpuSwVersion = cpuSwVersion;
            this.btVersion = btVersion;
            this.hmiVersion = hmiVersion;
        }

        @Override public String getVersion(int ordinal) {
            switch (ordinal) {
                case 1: return mcuVersion;
                case 3: return cpuSwVersion;
                case 8: return btVersion;
                case 11: return hmiVersion;
                default: return null;
            }
        }
    }

    static final class PackagePrivateReverseProxy implements PublicReverse {
        private final boolean reverseState;
        private final int vehicleType;
        private final int cameraType;

        PackagePrivateReverseProxy(boolean reverseState, int vehicleType, int cameraType) {
            this.reverseState = reverseState;
            this.vehicleType = vehicleType;
            this.cameraType = cameraType;
        }

        @Override public boolean getReverseState() { return reverseState; }
        @Override public int getVehicleType() { return vehicleType; }
        @Override public int getCameraType() { return cameraType; }
    }
}
