#!/usr/bin/env bash
# 重建大小写敏感的达梦测试实例（5237）。前提：laglangyue/dmdb8:latest 已导入本地 Docker。
export MSYS_NO_PATHCONV=1
docker rm -f dm8-sensitive
docker run -d --name dm8-sensitive -p 5237:5237 laglangyue/dmdb8:latest
sleep 10
# instance_name 必须与镜像内置实例（DMSERVER）不同，否则同容器内重名无法启动
docker exec dm8-sensitive sh -c 'cd /opt/dmdbms/bin && ./dminit path=/opt/dmdbms/data/dbcs2 db_name=DMCS instance_name=DMCS port_num=5237 case_sensitive=Y page_size=16'
docker exec -u dmdba -d dm8-sensitive sh -c 'cd /opt/dmdbms/bin && ./dmserver path=/opt/dmdbms/data/dbcs2/DMCS/dm.ini > /opt/dmdbms/data/dbcs2/dmserver.out 2>&1'

