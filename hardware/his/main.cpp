#include <Arduino.h>
#include <NimBLEDevice.h>
#include<Wire.h>


#define SERVICE_UUID        "4fafc201-1fb5-459e-8fcc-c5c9c331914b"
#define CHARACTERISTIC_UUID "beb5483e-36e1-4688-b7f5-ea07361b26a8"

bool isRolling = false;                 // 当前是否在转动
unsigned long rollEndTime = 0;          // 转动结束的时间戳（millis）
const unsigned long ROLL_INCREMENT_MS = 1500;  // 每次收到指令增加的转动时间（毫秒），按需调整

int pin =10;
void roll(){
    digitalWrite(pin,HIGH);
    digitalWrite(8,LOW);
}
void unroll(){
    digitalWrite(pin,LOW);
    digitalWrite(8,HIGH);
}



char defaultData[128] = "fuck.door.end.";
int rollTime = 0;
std::string recivedData;
class MyServerCallbacks : public NimBLEServerCallbacks {
    void onConnect(NimBLEServer* pServer, NimBLEConnInfo& connInfo) override {
        Serial.printf("设备已连接: %s\n", connInfo.getAddress().toString().c_str());
        
    }
    void onDisconnect(NimBLEServer* pServer, NimBLEConnInfo& connInfo, int reason) override {
        Serial.println("设备已断开，重新开始广播...");
        NimBLEDevice::startAdvertising();
    }
};

// ✅ v2.x 回调签名：onWrite 多了 NimBLEConnInfo& 参数
class MyCharCallbacks : public NimBLECharacteristicCallbacks {
    void onWrite(NimBLECharacteristic* pCharacteristic, NimBLEConnInfo& connInfo) override {
        std::string value = pCharacteristic->getValue();
        Serial.printf("收到数据: %s\n", value.c_str());
        recivedData = value;
    }
};

void initBle(){
        Serial.begin(115200);
    Serial.println("ESP32-C3 NimBLE v2.x 启动中...");

    NimBLEDevice::init("ESP32-C3");

    static NimBLEServer *pServer = NimBLEDevice::createServer();
    pServer->setCallbacks(new MyServerCallbacks());

    static NimBLEService *pService = pServer->createService(SERVICE_UUID);

    static NimBLECharacteristic *pCharacteristic = pService->createCharacteristic(
        CHARACTERISTIC_UUID,
        NIMBLE_PROPERTY::READ |
        NIMBLE_PROPERTY::WRITE |
        NIMBLE_PROPERTY::NOTIFY
    );

    pCharacteristic->setCallbacks(new MyCharCallbacks());
    pCharacteristic->setValue("Hello NimBLE");

    pService->start();

    // 开始广播
    NimBLEAdvertising *pAdvertising = NimBLEDevice::getAdvertising();
    pAdvertising->addServiceUUID(SERVICE_UUID);

    pAdvertising->setName("ESP32-C3");  


    pAdvertising->setMinInterval(160); 
    pAdvertising->setMaxInterval(160); 
    
    pAdvertising->start();

    Serial.println("BLE 广播已启动，等待连接...");
}


#define MPU_ADDR 0x68

void setup() {
  Serial.begin(115200);
  Wire.begin(8, 9);

  // 唤醒 MPU6050
  Wire.beginTransmission(MPU_ADDR);
  Wire.write(0x6B);
  Wire.write(0x00);
  Wire.endTransmission();

  delay(100);
}


void loop() {
  int16_t gx, gy, gz;

  Wire.beginTransmission(MPU_ADDR);
  Wire.write(0x43);              // GYRO_XOUT_H
  Wire.endTransmission(false);
  Wire.requestFrom(MPU_ADDR, 6); // 陀螺仪只有 6 字节

  if (Wire.available() >= 6) {
    gx = Wire.read() << 8 | Wire.read(); // 0x43, 0x44
    gy = Wire.read() << 8 | Wire.read(); // 0x45, 0x46
    gz = Wire.read() << 8 | Wire.read(); // 0x47, 0x48

    // 默认量程 ±250°/s，灵敏度 131 LSB/°/s
    float gx_dps = gx / 131.0f;
    float gy_dps = gy / 131.0f;
    float gz_dps = gz / 131.0f;

    Serial.printf("Gyro: %.2f %.2f %.2f dps\n", gx_dps, gy_dps, gz_dps);
  }

  delay(100);
}


