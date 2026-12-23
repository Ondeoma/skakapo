<script lang="scala">
import skakapo.web.*
import skakapo.web.parts.*
import skakapo.shared.*

// クレジット（Claude API の費用. ドル）: 更新のしかたが違う3つの枠（skakapo の予算・プランの API クレジット・Anthropic の月の上限）と、人ごとの上限
case class Edit(user: UserCreditDto, mode: RV[String], amount: RV[String])

case class State(settings: RV[Option[AdminSettingsDto]] = RV(None), budget: RV[String] = RV(""), budgetDay: RV[String] = RV("1"),
                 defaultCap: RV[String] = RV(""), plan: RV[String] = RV(""), planDay: RV[String] = RV("1"), planStop: RV[Boolean] = RV(false),
                 spend: RV[String] = RV(""), credits: RV[Option[AdminCreditsDto]] = RV(None), edit: RV[Option[Edit]] = RV(None))

def initState() = State()

def mounted(s: State): Unit = load(s)

def load(s: State): Unit = {
  Toasts.report(Api.adminSettings()) { d =>
    val a = d.agent
    s.settings := Some(d)
    s.budget := a.monthlyBudgetUsd.fold("")(amount)
    s.budgetDay := a.budgetResetDay.toString
    s.defaultCap := a.defaultUserCapUsd.fold("")(amount)
    s.plan := a.planCreditUsd.fold("")(amount)
    s.planDay := a.planResetDay.toString
    s.planStop := a.planCreditStop
    s.spend := a.spendLimitUsd.fold("")(amount)
  }
  loadCredits(s)
}
def loadCredits(s: State): Unit = Toasts.report(Api.adminCredits())(c => s.credits := Some(c))

/** 全体の予算も利用者ごとの上限もない（費用が際限なく積み上がる）. */
def noLimit(s: State) = s.settings.mapC(_.exists(d => d.agent.monthlyBudgetUsd.isEmpty && d.agent.defaultUserCapUsd.isEmpty))

def amount(v: Double): String = Usd.fmt(v).drop(1)
/** 空なら決めない（None）. 数字でなければ Left */
def parse(v: String): Either[String, Option[Double]] =
  if (v.trim.isEmpty) Right(None) else v.trim.stripPrefix("$").toDoubleOption.filter(_ >= 0).map(Some(_)).toRight("金額は 0 以上の数で入れてください")

def parseDay(v: String): Either[String, Int] =
  v.trim.toIntOption.filter(d => d >= 1 && d <= 31).toRight("更新日は 1〜31 で入れてください")

def saveLimits(s: State): Unit = s.settings.v.foreach { d =>
  val next = for {
    b <- parse(s.budget.v)
    bd <- parseDay(s.budgetDay.v)
    c <- parse(s.defaultCap.v)
    p <- parse(s.plan.v)
    pd <- parseDay(s.planDay.v)
    l <- parse(s.spend.v)
  } yield d.agent.copy(monthlyBudgetUsd = b, budgetResetDay = bd, defaultUserCapUsd = c, planCreditUsd = p, planResetDay = pd,
    planCreditStop = s.planStop.v, spendLimitUsd = l)
  next match {
    case Left(e) => Toasts.show(e, error = true)
    case Right(a) => Toasts.report(Api.saveAdminSettings(AdminSettingsReq(a, d.trackers))) { _ =>
      Toasts.show("保存しました"); load(s); Store.refresh()
    }
  }
}

def open(s: State, u: UserCreditDto): Unit = s.edit := Some(Edit(u,
  RV(u.capOverride match { case None => "default"; case Some(None) => "none"; case Some(Some(_)) => "amount" }),
  RV(u.capOverride.flatten.fold("")(amount))))

def saveCap(s: State, e: Edit): Unit = {
  val req = e.mode.v match {
    case "default" => Right(UserCapReq(useDefault = true))
    case "none"    => Right(UserCapReq(useDefault = false, None))
    case _         => parse(e.amount.v).flatMap(_.toRight("金額を入れてください")).map(v => UserCapReq(useDefault = false, Some(v)))
  }
  req match {
    case Left(err) => Toasts.show(err, error = true)
    case Right(r) => Toasts.report(Api.setUserCap(e.user.user.id, r))(_ => { s.edit := None; loadCredits(s); Store.refresh() })
  }
}

def edits(s: State) = s.edit.mapC(_.toList)
def capText(u: UserCreditDto): String = u.cap.fold("上限なし")(Usd.fmt) + (if (u.capOverride.isDefined) "（個別）" else "（既定）")
def remainText(u: UserCreditDto): String = u.cap.fold("—")(c => Usd.fmt(math.max(c - u.used, 0)))
def users(s: State) = s.credits.mapC(_.toList.flatMap(_.users))
/** 枠の今の様子（保存してある設定で数えたもの）. */
def status(s: State, f: AdminCreditsDto => CreditPoolDto, unset: String = "未設定") = s.credits.mapC(_.fold("")(c => s"${Fmt.pool(f(c), unset)}・${Fmt.poolReset(f(c))}"))
def defaultText(s: State) = s.settings.mapC(_.flatMap(_.agent.defaultUserCapUsd).fold("上限なし")(Usd.fmt))
</script>

<template>
  <form @submit.prevent="saveLimits(s)">
    <p class="small muted">金額は、{{ AppNames.self }} が実行ごとにトークン数とモデルの単価から計算した Claude API の費用です。Anthropic から読んだ残高ではないので、同じ組織の API キーをほかでも使っていると、実際の残りはこれより少なくなります。</p>
    <section class="panel">
      <h3>{{ AppNames.self }} の予算</h3>
      <p class="small muted">{{ AppNames.self }} の中で決める上限です。達すると、新しい依頼と返事を断り、動いている作業も次のターンの前で止めます。</p>
      <p v-if="noLimit(s)" class="error small">全体の予算も利用者ごとの上限もありません。ログインできる人が依頼を続けるだけで、費用が際限なく積み上がります。</p>
      <div class="row">
        <label class="field"><span>全体の月の予算（ドル. 空なら決めない）</span><input type="text" inputmode="decimal" v-model="s.budget" placeholder="例: 300"></label>
        <label class="field"><span>利用者ごとの月の上限の既定（ドル. 空なら上限なし）</span><input type="text" inputmode="decimal" v-model="s.defaultCap" placeholder="例: 20"></label>
        <label class="field day"><span>更新日（毎月）</span><input type="number" min="1" max="31" v-model="s.budgetDay"></label>
      </div>
      <p class="small now">全体: {{ status(s, _.budget, "上限なし") }}</p>
    </section>
    <section class="panel">
      <h3>プランの API クレジット</h3>
      <p class="small muted">Claude の Max・Ultra・Team プランに毎月付くクレジットです。プランの請求日に更新され、使い残しは繰り越されません。額と請求日は claude.ai の請求の画面で確かめてください。</p>
      <div class="row">
        <label class="field"><span>毎月の額（ドル. 空なら使っていない）</span><input type="text" inputmode="decimal" v-model="s.plan" placeholder="例: 100"></label>
        <label class="field day"><span>更新日（プランの請求日）</span><input type="number" min="1" max="31" v-model="s.planDay"></label>
      </div>
      <label class="check"><input type="checkbox" v-model="s.planStop"> 使い切ったら依頼を止める（外すと、買ったクレジットで続けます）</label>
      <p class="small now">{{ status(s, _.plan) }}</p>
    </section>
    <section class="panel">
      <h3>Anthropic の月の上限</h3>
      <p class="small muted">Claude Console の「Spend limits」と同じ額を入れておくと、API がエラーを返す前に依頼を止めます。更新は毎月1日 0:00（UTC）で、変えられません。ここで変えても、Console の設定は変わりません。</p>
      <div class="row">
        <label class="field"><span>月の上限（ドル. 空なら見張らない）</span><input type="text" inputmode="decimal" v-model="s.spend" placeholder="例: 500"></label>
      </div>
      <p class="small now">{{ status(s, _.spend) }}</p>
    </section>
    <p class="small muted">更新は、その日の 0:00（UTC. 日本時間の 9:00）です。その日がない月は、月の最後の日に更新します。</p>
    <div class="actions"><button type="submit" class="primary">保存</button></div>
  </form>
  <div class="panel">
    <div class="table-wrap">
      <table class="list">
        <thead><tr><th>利用者</th><th class="num">使用</th><th>上限</th><th class="num">残り</th><th class="num">実行</th><th></th></tr></thead>
        <tbody>
          <tr v-for="u in users(s)" class="click" @click="open(s, u)">
            <td><span class="who"><Avatar :user="Some(u.user.person)" :size="22" /> {{ u.user.name }}</span></td>
            <td class="num">{{ Usd.fmt(u.used) }}</td>
            <td>{{ capText(u) }}</td>
            <td class="num">{{ remainText(u) }}</td>
            <td class="num">{{ u.runs.toString }}</td>
            <td><button class="ghost small">上限変更</button></td>
          </tr>
        </tbody>
      </table>
    </div>
  </div>
  <Modal v-for="e in edits(s)" :onClose="_ => s.edit := None">
    <h2>{{ e.user.user.name }} の月の上限</h2>
    <form @submit.prevent="saveCap(s, e)">
      <label class="row"><input type="radio" name="cap" value="default" :checked='e.mode.v == "default"' @change='e.mode := "default"'> 既定（{{ defaultText(s) }}）</label>
      <label class="row"><input type="radio" name="cap" value="none" :checked='e.mode.v == "none"' @change='e.mode := "none"'> 上限なし</label>
      <label class="row"><input type="radio" name="cap" value="amount" :checked='e.mode.v == "amount"' @change='e.mode := "amount"'> 金額を決める
        <input type="text" inputmode="decimal" v-model="e.amount" placeholder="例: 50" class="amount" :disabled='e.mode.v != "amount"'> ドル</label>
      <p class="small muted">今の期間の使用: {{ Usd.fmt(e.user.used) }}</p>
      <div class="actions"><button type="button" @click="s.edit := None">やめる</button><button type="submit" class="primary">保存</button></div>
    </form>
  </Modal>
</template>

<style scoped>
.row { align-items: flex-end; gap: .8rem; flex-wrap: wrap; }
h3 { margin: 0 0 .3rem; }
.day input { width: 6rem; }
.check { display: flex; align-items: center; gap: .4rem; }
.now { margin: .5rem 0 0; }
.who { display: inline-flex; align-items: center; gap: .4rem; }
.amount { width: 7rem; margin-left: .4rem; }
</style>
