#!/usr/bin/env bash
set -euo pipefail

ADB="/Users/yuzucheng/Library/Android/sdk/platform-tools/adb"
MODE="${1:-highway_exit}"

case "$MODE" in
  highway_exit)
    echo ">>> 注入高德高速出口场景（前方 260m 右转进匝道，限速 100，中州大道 → 南三环立交）"
    "$ADB" shell am broadcast -a AUTONAVI_STANDARD_BROADCAST_SEND \
      --ei KEY_TYPE 10001 \
      --ei ROAD_TYPE 0 \
      --ei LIMITED_SPEED 100 \
      --ei ICON 5 \
      --ei SEG_REMAIN_DIS 260 \
      --ei ROUTE_REMAIN_DIS 42600 \
      --ei ROUTE_REMAIN_TIME 1680 \
      --es CUR_ROAD_NAME "中州大道" \
      --es NEXT_ROAD_NAME "南三环立交桥出口" \
      --es CAR_LATITUDE "34.7466" \
      --es CAR_LONGITUDE "113.6253" \
      --es CAR_DIRECTION "12.0"
    "$ADB" shell am broadcast -a AUTONAVI_STANDARD_BROADCAST_SEND \
      --ei KEY_TYPE 10065 \
      --es LATITUDE "34.7466" \
      --es LONGITUDE "113.6253" \
      --es SPEED "88.0" \
      --es BEARING "12.0"
    ;;
  city_redlight)
    echo ">>> 注入高德城区红绿灯场景（前方 85m 左转，红灯倒计时 18s，限速 60）"
    "$ADB" shell am broadcast -a AUTONAVI_STANDARD_BROADCAST_SEND \
      --ei KEY_TYPE 10001 \
      --ei ROAD_TYPE 2 \
      --ei LIMITED_SPEED 60 \
      --ei ICON 2 \
      --ei SEG_REMAIN_DIS 85 \
      --ei ROUTE_REMAIN_DIS 8400 \
      --ei ROUTE_REMAIN_TIME 720 \
      --ei TRAFFIC_LIGHT_NUM 3 \
      --es CUR_ROAD_NAME "金水路" \
      --es NEXT_ROAD_NAME "花园路" \
      --es CAR_LATITUDE "34.7632" \
      --es CAR_LONGITUDE "113.6815" \
      --es CAR_DIRECTION "88.0"
    "$ADB" shell am broadcast -a AUTONAVI_STANDARD_BROADCAST_SEND \
      --ei KEY_TYPE 60073 \
      --ei trafficLightStatus 2 \
      --ei redLightCountDownSeconds 18
    ;;
  lanes)
    SPEC="${2:-S,S*,S*,SR*}"
    echo ">>> 注入车道级引导：$SPEC"
    "$ADB" shell am broadcast -a AUTONAVI_STANDARD_BROADCAST_SEND \
      --ei KEY_TYPE 99998 \
      --es LANE_SPEC "$SPEC"
    ;;
  *)
    echo "用法: $0 [highway_exit | city_redlight | lanes]"
    exit 1
    ;;
esac
