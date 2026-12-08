#!/usr/bin/env bash
# Read-only capacity + health audit of the Synq prod VM. Changes NOTHING.
# Run from a laptop:  ssh -o BatchMode=yes deploy@62.171.173.25 'bash -s' < server_audit.sh > audit.txt 2>&1
# The deploy user has NOPASSWD sudo; journald is NOT readable by it — app logs are /opt/logs/*.log.
set -u
sec(){ printf '\n===== %s =====\n' "$1"; }
PSQL(){ sudo -n -u postgres env PGTZ=Africa/Nairobi psql -d synq_africa_rds -X -A -F' | ' -P footer=off -c "$1" 2>&1; }
APP_LOG=/opt/logs/smart_gate_springboot-0.0.1-SNAPSHOT.log
GW_LOG=/opt/logs/sms_smmp_gateway-0.0.1-SNAPSHOT.log

sec "HOST";   hostnamectl 2>/dev/null | grep -E 'Operating|Kernel|Virtual'; uptime
sec "CPU";    nproc; cat /proc/loadavg; vmstat 1 5 | tail -4
sec "MEMORY"; free -m; swapon --show; sysctl vm.swappiness; echo "(expect /swapfile 4G, swappiness 10; heavy swap use = RAM is short)"
sec "DISK";   df -hT -x tmpfs -x devtmpfs | grep -v loop; (command -v iostat >/dev/null && iostat -xm 1 3 | tail -8) || echo "iostat missing"
sec "OOM (30d)"; sudo -n journalctl -k --since -30d --no-pager 2>/dev/null | grep -icE 'out of memory|oom-kill'
sec "TOP RSS"; ps -eo pid,rss,pcpu,etime,args --sort=-rss | head -8 | cut -c1-160

sec "SERVICES"
for u in sms-app smmp-app postgresql@16-main rabbitmq-server redis-server nginx; do
  printf '%-22s %s  since %s  restarts=%s\n' "$u" "$(systemctl is-active $u)" \
    "$(systemctl show $u -p ActiveEnterTimestamp --value)" "$(systemctl show $u -p NRestarts --value)"
done
for u in sms-app smmp-app; do P=$(systemctl show $u -p MainPID --value)
  echo "$u heap flags: $(tr '\0' '\n' < /proc/$P/environ 2>/dev/null | grep JAVA_TOOL_OPTIONS | cut -c1-120)"
  echo "$u threads=$(grep Threads /proc/$P/status | awk '{print $2}') fds=$(sudo -n ls /proc/$P/fd 2>/dev/null | wc -l) $(grep 'open files' /proc/$P/limits | awk '{print "fd_limit="$4}')"
done
ls -l /opt/apps/*.jar

sec "LOGS (size / rotation)"; ls -lh /opt/logs/ | tail -n +2; cat /etc/logrotate.d/synq-apps 2>/dev/null | head -3

sec "APP: ERROR/WARN types, last 200k lines"
tail -n 200000 "$APP_LOG" | grep -aE '^20[0-9-]+T.* (ERROR|WARN) ' | sed -E 's/^.{0,40}(ERROR|WARN) [0-9]+ --- \[[^]]*\] /\1 /' \
  | cut -c1-150 | sed -E 's/[0-9a-f-]{36}|[0-9]{9,}/#/g' | sort | uniq -c | sort -rn | head -15
sec "APP: Safaricom carrier latency + batch size (last 200k lines)"
tail -n 200000 "$APP_LOG" | grep -ao 'sent size=[0-9]* msgCode=[^ ]* carrierMs=[0-9]*' \
  | sed -E 's/sent size=([0-9]+).*carrierMs=([0-9]+)/\1 \2/' | sort -k2 -n \
  | awk '{s[NR]=$1;c[NR]=$2;t+=$1} END{if(NR) printf "requests=%d msgs=%d avg_batch=%.1f p50=%sms p95=%sms p99=%sms\n",NR,t,t/NR,c[int(NR*.5)],c[int(NR*.95)],c[int(NR*.99)]}'
sec "GATEWAY: ERROR/WARN types, last 200k lines"
tail -n 200000 "$GW_LOG" | grep -aE '^20[0-9-]+T.* (ERROR|WARN) ' | sed -E 's/^.{0,60}(ERROR|WARN) [0-9]+ --- \[[^]]*\] \[[^]]*\] /\1 /' \
  | cut -c1-150 | sed -E 's/[0-9a-f-]{36}|MSG[0-9a-f]+|[0-9]{9,}/#/g' | sort | uniq -c | sort -rn | head -12

sec "RABBITMQ"
sudo -n rabbitmqctl list_queues name messages messages_unacknowledged consumers </dev/null 2>/dev/null | column -t
sudo -n rabbitmqctl status </dev/null 2>/dev/null | grep -iE 'watermark|disk free limit|alarms' -A1 | head -8
sudo -n cat /etc/rabbitmq/rabbitmq.conf 2>/dev/null

sec "REDIS"; redis-cli info memory 2>/dev/null | grep -E 'used_memory_human|maxmemory_human|maxmemory_policy' || echo "(needs auth — skip)"

sec "PG: settings (pending_restart=t means a restart is owed)"
PSQL "select name, setting, unit, source, pending_restart from pg_settings where name in ('max_connections','shared_buffers','effective_cache_size','work_mem','maintenance_work_mem','random_page_cost','effective_io_concurrency','max_wal_size','checkpoint_completion_target','wal_compression','synchronous_commit','shared_preload_libraries','idle_in_transaction_session_timeout','log_min_duration_statement','TimeZone') order by 1;"
PSQL "select pg_postmaster_start_time() started;"
sec "PG: connections"
PSQL "select coalesce(application_name,'') app, usename, state, count(*) from pg_stat_activity where datname='synq_africa_rds' group by 1,2,3 order by 4 desc;"
PSQL "select pid, now()-xact_start dur, state, left(query,100) q from pg_stat_activity where xact_start < now()-interval '1 minute' and datname='synq_africa_rds';"
sec "PG: cache hit over the next 30s (cumulative figure is meaningless after tuning)"
a=$(PSQL "select sum(blks_hit)||' '||sum(blks_read) from pg_stat_database where datname='synq_africa_rds';" | tail -1); sleep 30
b=$(PSQL "select sum(blks_hit)||' '||sum(blks_read) from pg_stat_database where datname='synq_africa_rds';" | tail -1)
echo "$a $b" | awk '{h=$3-$1;r=$4-$2; if(h+r) printf "hits=%d reads=%d hit%%=%.2f (reads mostly come from OS page cache; check vmstat bi)\n",h,r,100*h/(h+r)}'
sec "PG: tables — size, dead tuples, write churn (upd per live row), HOT %"
PSQL "select schemaname||'.'||relname t, pg_size_pretty(pg_total_relation_size(relid)) size, n_live_tup live, n_dead_tup dead,
 round(n_tup_upd::numeric/nullif(n_live_tup,0),1) upd_per_row, round(100.0*n_tup_hot_upd/nullif(n_tup_upd,0)) hot_pct,
 last_autovacuum::date last_av from pg_stat_user_tables order by pg_total_relation_size(relid) desc limit 12;"
sec "PG: unused / invalid indexes on big tables"
PSQL "select s.relname, s.indexrelname, pg_size_pretty(pg_relation_size(s.indexrelid)) sz, s.idx_scan from pg_stat_user_indexes s join pg_index i using (indexrelid) where s.relname in ('message_queue_arc','inbound_dlr','smpp_message_log') and not i.indisunique and s.idx_scan < 50 order by pg_relation_size(s.indexrelid) desc;"
PSQL "select indexrelid::regclass from pg_index where not indisvalid;"
sec "PG: top queries by total time / by mean (pg_stat_statements, since last restart)"
PSQL "select calls, round(mean_exec_time::numeric) mean_ms, round(max_exec_time::numeric) max_ms, round(total_exec_time::numeric/1000) total_s, shared_blks_read rd, left(regexp_replace(query,'\s+',' ','g'),110) q from pg_stat_statements order by total_exec_time desc limit 12;"
PSQL "select calls, round(mean_exec_time::numeric) mean_ms, left(regexp_replace(query,'\s+',' ','g'),110) q from pg_stat_statements where calls > 2 order by mean_exec_time desc limit 8;"

sec "DATA: traffic by hour (last 24h) and status mix (last 2d)"
PSQL "select date_trunc('hour', msg_created_date) h, count(*) from msg.message_queue_arc where msg_created_date > localtimestamp - interval '24 hours' group by 1 order by 1;"
PSQL "select msg_status, msg_sender_level, count(*) from msg.message_queue_arc where msg_created_date > localtimestamp - interval '2 days' group by 1,2 order by 3 desc limit 15;"
sec "DATA: accuracy red flags"
PSQL "select 'SENT >24h with no DLR' k, count(*) from msg.message_queue_arc where msg_status='SENT' and msg_created_date between localtimestamp - interval '7 days' and localtimestamp - interval '24 hours'
 union all select 'ERROR, billed, retries exhausted (7d)', count(*) from msg.message_queue_arc where msg_status ilike 'ERROR%' and msg_sent_retried and msg_created_date > localtimestamp - interval '7 days'
 union all select 'PENDING_CREDIT (7d)', count(*) from msg.message_queue_arc where msg_status='PENDING_CREDIT' and msg_created_date > localtimestamp - interval '7 days'
 union all select 'PENDING_PROCESSING >10min', count(*) from msg.message_queue_arc where msg_status='PENDING_PROCESSING' and msg_created_date < localtimestamp - interval '10 minutes' and msg_created_date > localtimestamp - interval '7 days'
 union all select 'duplicate dedup keys', count(*) from (select msg_dedup_key from msg.message_queue_arc where msg_dedup_key is not null group by 1 having count(*)>1) x
 union all select 'schedules PENDING in the past', count(*) from msg.msg_schedule where sch_status='PENDING' and sch_release_time < to_char(localtimestamp,'YYYY-MM-DD HH24:MI')
 union all select 'active API keys past expiry', count(*) from js_core.api_key where active and expiration_date < localtimestamp;" 
sec "DATA: SMPP receipts — outbox backlog and DLR->client latency (last hour)"
PSQL "select state, count(*), min(created_at) oldest from smpp.inbound_dlr where state<>'DELIVERED' group by 1;"
PSQL "select count(*) n, round(avg(extract(epoch from d.forwarded_at-a.msg_delivered_date))::numeric,2) avg_s,
 round(percentile_cont(.95) within group (order by extract(epoch from d.forwarded_at-a.msg_delivered_date))::numeric,2) p95_s
 from smpp.inbound_dlr d join msg.message_queue_arc a on a.msg_dedup_key=d.dedup_key
 where d.forwarded_at > localtimestamp - interval '1 hour' and a.msg_delivered_date > localtimestamp - interval '1 hour';"
sec "DATA: HTTP client callbacks backlog"
PSQL "select msg_client_delivery_status, count(*) from msg.message_queue_arc where msg_callback_url is not null and msg_created_date > localtimestamp - interval '2 days' group by 1;"

sec "NGINX"; sudo -n nginx -T 2>/dev/null | grep -E 'worker_processes|worker_connections|keepalive_timeout|proxy_read_timeout|limit_req|client_max_body' | sort -u
sec "EXPOSED PORTS + FIREWALL (only 22, 80, 443, 2775 should face the internet; 8443 only if a carrier posts to it directly)"
sudo -n ss -ltnp | awk 'NR>1{print $4, $6}' | grep -vE '127\.0\.0\.|\[::1\]' | cut -c1-80
sudo -n ufw status 2>&1 | head -1; echo "iptables INPUT policy: $(sudo -n iptables -S INPUT 2>/dev/null | head -1)"
echo; echo "== audit done =="
