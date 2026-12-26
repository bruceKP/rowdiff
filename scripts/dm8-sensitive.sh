#!/usr/bin/env bash
# 重建大小写敏感的达梦测试实例（5237）。前提：laglangyue/dmdb8:latest 已导入本地 Docker。
#
# 注意：脚本会删除并重建 dm8-sensitive 容器，容器里原有的数据（其中的全部表和数据文件）随之丢失，不可恢复。
# 这个实例只用于测试，不要往里面放需要保留的数据。
#
# 任何一步失败就立即退出，不带着失败的步骤继续往下做（例如容器没起来却继续去初始化实例）。
set -e
export MSYS_NO_PATHCONV=1
# 容器还不存在时 docker rm 会报错退出，这一步允许失败：这种情况正是第一次运行
docker rm -f dm8-sensitive 2>/dev/null || true
docker run -d --name dm8-sensitive -p 5237:5237 laglangyue/dmdb8:latest
sleep 10
# instance_name 必须与镜像内置实例（DMSERVER）不同，否则同容器内重名无法启动
docker exec dm8-sensitive sh -c 'cd /opt/dmdbms/bin && ./dminit path=/opt/dmdbms/data/dbcs2 db_name=DMCS instance_name=DMCS port_num=5237 case_sensitive=Y page_size=16'
docker exec -u dmdba -d dm8-sensitive sh -c 'cd /opt/dmdbms/bin && ./dmserver path=/opt/dmdbms/data/dbcs2/DMCS/dm.ini > /opt/dmdbms/data/dbcs2/dmserver.out 2>&1'

