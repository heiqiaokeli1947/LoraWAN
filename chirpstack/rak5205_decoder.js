// RAK5205 / RAK7205 TLV Payload Decoder for ChirpStack v4
// 字段来源：RAK 官方 tracker 固件 TLV（2 字节 Data Flag + 数据）
// 注意：GPS 字段只有定位成功时才存在，室内无定位属于正常情况。
function decodeUplink(input) {
  var bytes = input.bytes;
  var data = {};
  var warnings = [];
  var i = 0;

  function readInt16(offset) {
    var v = (bytes[offset] << 8) | bytes[offset + 1];
    if (v & 0x8000) {
      v -= 0x10000;
    }
    return v;
  }

  function readInt24(offset) {
    var v = (bytes[offset] << 16) | (bytes[offset + 1] << 8) | bytes[offset + 2];
    if (v & 0x800000) {
      v -= 0x1000000;
    }
    return v;
  }

  while (i + 2 <= bytes.length) {
    var flag = (bytes[i] << 8) | bytes[i + 1];
    i += 2;

    if (flag === 0x0188) {
      // GPS: 纬度 3B, 经度 3B, 海拔 3B
      if (i + 9 > bytes.length) {
        warnings.push("GPS TLV truncated");
        break;
      }
      data.latitude = Number((readInt24(i) * 0.0001).toFixed(6));
      data.longitude = Number((readInt24(i + 3) * 0.0001).toFixed(6));
      data.altitude = Number((readInt24(i + 6) * 0.01).toFixed(1));
      i += 9;
    } else if (flag === 0x0267) {
      // 温度: 2B signed, 0.1 摄氏度
      if (i + 2 > bytes.length) {
        warnings.push("Temperature TLV truncated");
        break;
      }
      data.temperature = Number((readInt16(i) * 0.1).toFixed(1));
      i += 2;
    } else if (flag === 0x0673) {
      // 气压: 2B signed, 0.1 hPa
      if (i + 2 > bytes.length) {
        warnings.push("Pressure TLV truncated");
        break;
      }
      data.pressure = Number((readInt16(i) * 0.1).toFixed(1));
      i += 2;
    } else if (flag === 0x0768) {
      // 湿度: 1B, 0.5 %RH
      if (i + 1 > bytes.length) {
        warnings.push("Humidity TLV truncated");
        break;
      }
      data.humidity = Number((bytes[i] * 0.5).toFixed(1));
      i += 1;
    } else if (flag === 0x0371) {
      // 三轴加速度: 3 x 2B signed, 0.001 g
      if (i + 6 > bytes.length) {
        warnings.push("Acceleration TLV truncated");
        break;
      }
      data.accelerationX = Number((readInt16(i) * 0.001).toFixed(3));
      data.accelerationY = Number((readInt16(i + 2) * 0.001).toFixed(3));
      data.accelerationZ = Number((readInt16(i + 4) * 0.001).toFixed(3));
      i += 6;
    } else if (flag === 0x0402) {
      // 气体阻力: 2B signed, 0.01 kOhm
      if (i + 2 > bytes.length) {
        warnings.push("Gas resistance TLV truncated");
        break;
      }
      data.gasResistance = Number((readInt16(i) * 0.01).toFixed(2));
      i += 2;
    } else if (flag === 0x0802) {
      // 电池电压: 2B signed, 0.01 V
      if (i + 2 > bytes.length) {
        warnings.push("Battery TLV truncated");
        break;
      }
      data.battery = Number((readInt16(i) * 0.01).toFixed(2));
      i += 2;
    } else {
      // 未知字段无法确定长度，停止解析，避免错位
      warnings.push("Unknown TLV flag 0x" + flag.toString(16));
      break;
    }
  }

  return {
    data: data,
    warnings: warnings,
    errors: []
  };
}
