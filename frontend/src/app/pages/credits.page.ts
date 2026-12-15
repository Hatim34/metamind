import { Component, OnDestroy, inject, signal } from '@angular/core';
import { DatePipe, DecimalPipe } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, RouterLink } from '@angular/router';
import { ApiService, CreditAccount, CreditPackOption, Invoice } from '../api.service';
import { saveFile } from '../core/download';
import { I18nService, TranslatePipe } from '../core/i18n';
import { SessionService } from '../core/session.service';
import { ToastService } from '../core/toast.service';

const PAYMENT_REFERENCE_KEY = 'metamind.paiement.reference';

/** Crédits (B9, B10) : solde, achat via Stripe Checkout avec CGV et renonciation à la rétractation, historique et factures. */
@Component({
  standalone: true,
  imports: [FormsModule, RouterLink, DatePipe, DecimalPipe, TranslatePipe],
  template: `
    <div class="m-wrap m-page">
      @if (returning()) {
        <div class="m-banner" [class.m-banner--warn]="paymentState() !== 'confirme'" role="status">
          @switch (paymentState()) {
            @case ('confirme') { {{ 'Paiement confirmé, vos crédits ont été ajoutés.' | t }} }
            @case ('echec') { {{ 'Le paiement n\\'a pas abouti. Aucun crédit n\\'a été ajouté ; vous pouvez réessayer.' | t }} }
            @case ('long') { {{ 'Stripe n\\'a pas encore confirmé le paiement. Vos crédits seront ajoutés automatiquement dès sa confirmation ; rechargez la page dans quelques minutes.' | t }} }
            @default { {{ 'Paiement en cours de confirmation…' | t }} }
          }
        </div>
      }
      @if (!session.isAdmin()) {
      <div class="m-credits-top">
        <div class="m-balance">
          <span>{{ 'Solde de' | t }} {{ account()?.balance?.institution }}</span>
          <strong>{{ account()?.balance?.balance ?? '–' }} <small>{{ 'crédits' | t }}</small></strong>
          <span class="m-small">{{ '1 crédit = 1 extraction réussie.' | t }}</span>
        </div>
        <div class="m-packs">
          @for (pack of packs(); track pack.id) {
            <div class="m-pack" [class.is-on]="chosen()?.id === pack.id">
              <strong>{{ pack.credits }} {{ 'crédits' | t }}</strong>
              <span class="m-pack__price">{{ pack.amount | number: '1.0-2' }} {{ pack.currency.toUpperCase() === 'EUR' ? '€' : pack.currency }}</span>
              <span class="m-muted m-small">{{ (pack.amount / pack.credits) | number: '1.2-2' }} € {{ 'par extraction' | t }}</span>
              <button type="button" class="m-btn" [class.m-btn--primary]="chosen()?.id === pack.id" [class.m-btn--ghost]="chosen()?.id !== pack.id" (click)="choose(pack)">{{ 'Choisir' | t }}</button>
            </div>
          } @empty {
            <p class="m-muted">{{ 'Aucune offre disponible pour le moment.' | t }}</p>
          }
        </div>
      </div>

      @if (chosen(); as pack) {
        <form class="m-sheet m-sheet--pad m-stack" (ngSubmit)="pay(pack)">
          <strong>{{ pack.credits }} {{ 'crédits pour' | t }} {{ pack.amount | number: '1.0-2' }} €</strong>
          <label class="m-check"><input type="checkbox" name="cgv" [(ngModel)]="cgv" /> <span>{{ 'J\\'accepte les' | t }} <a routerLink="/legal" fragment="cgv">{{ 'conditions générales de vente' | t }}</a>.</span></label>
          <label class="m-check"><input type="checkbox" name="retractation" [(ngModel)]="waiver" /> <span>{{ 'Je demande l\\'accès immédiat aux crédits et renonce à mon droit de rétractation de 14 jours.' | t }}</span></label>
          <div class="m-actions">
            <button type="submit" class="m-btn m-btn--primary" [disabled]="!cgv || !waiver || busy()">{{ 'Payer avec Stripe' | t }}</button>
            <button type="button" class="m-btn m-btn--ghost" (click)="chosen.set(null)">{{ 'Annuler' | t }}</button>
          </div>
        </form>
      }

      <div class="m-tabs" role="tablist" [attr.aria-label]="'Crédits' | t">
        <button type="button" role="tab" [attr.aria-selected]="tab() === 'historique'" [class.is-on]="tab() === 'historique'" (click)="tab.set('historique')">
          {{ 'Historique' | t }} <span class="m-muted">{{ account()?.movements?.length ?? 0 }}</span>
        </button>
        <button type="button" role="tab" [attr.aria-selected]="tab() === 'factures'" [class.is-on]="tab() === 'factures'" (click)="tab.set('factures')">
          {{ 'Factures' | t }} <span class="m-muted">{{ invoices().length }}</span>
        </button>
      </div>

      @if (tab() === 'historique') {
      <section class="m-sheet m-scroll">
        <table class="m-table">
          <thead><tr><th>{{ 'Date' | t }}</th><th>{{ 'Opération' | t }}</th><th class="m-right">{{ 'Crédits' | t }}</th><th class="m-right">{{ 'Solde' | t }}</th></tr></thead>
          <tbody>
            @for (mv of account()?.movements ?? []; track mv.id) {
              <tr>
                <td class="m-muted">{{ mv.createdAt | date: 'dd/MM/yyyy HH:mm' }}</td>
                <td>{{ mv.description }}</td>
                <td class="m-right m-num" [class.m-pos]="mv.amount > 0">{{ mv.amount > 0 ? '+' : '' }}{{ mv.amount }}</td>
                <td class="m-right m-num">{{ mv.balanceAfter }}</td>
              </tr>
            } @empty {
              <tr><td colspan="4" class="m-empty">{{ 'Aucun mouvement.' | t }}</td></tr>
            }
          </tbody>
        </table>
      </section>
      }
      }

      @if (session.isAdmin() || tab() === 'factures') {
      <section class="m-sheet m-scroll">
        @if (session.isAdmin()) {
          <div class="m-sheet__head"><h2 class="m-h3">{{ 'Factures' | t }}</h2></div>
        }
        <table class="m-table">
          <thead><tr><th>{{ 'Numéro' | t }}</th><th>{{ 'Date' | t }}</th>@if (session.isAdmin()) {<th>{{ 'Institution' | t }}</th>}<th class="m-right">{{ 'Total TTC' | t }}</th><th></th></tr></thead>
          <tbody>
            @for (invoice of invoices(); track invoice.id) {
              <tr>
                <td>{{ invoice.number ?? '–' }}</td>
                <td class="m-muted">{{ invoice.issueDate | date: 'dd/MM/yyyy' }}</td>
                @if (session.isAdmin()) {<td>{{ invoice.institution }}</td>}
                <td class="m-right m-num">{{ invoice.grossAmount | number: '1.2-2' }} €</td>
                <td class="m-right">
                  @if (invoice.status === 'EMISE') {
                    <button type="button" class="m-btn m-btn--ghost m-btn--sm" (click)="download(invoice, 'pdf')">PDF</button>
                    <button type="button" class="m-btn m-btn--ghost m-btn--sm" (click)="download(invoice, 'xml')">XML Peppol</button>
                  } @else {
                    <span class="m-muted m-small">{{ 'En attente des données de facturation de l\\'institution' | t }}</span>
                  }
                </td>
              </tr>
            } @empty {
              <tr><td [attr.colspan]="session.isAdmin() ? 5 : 4" class="m-empty">{{ 'Aucune facture.' | t }}</td></tr>
            }
          </tbody>
        </table>
      </section>
      }
    </div>
  `
})
export class CreditsPage implements OnDestroy {
  private readonly api = inject(ApiService);
  readonly session = inject(SessionService);
  private readonly route = inject(ActivatedRoute);
  private readonly toasts = inject(ToastService);
  private readonly i18n = inject(I18nService);

  readonly account = signal<CreditAccount | null>(null);
  readonly packs = signal<CreditPackOption[]>([]);
  readonly chosen = signal<CreditPackOption | null>(null);
  readonly invoices = signal<Invoice[]>([]);
  readonly busy = signal(false);
  readonly returning = signal(this.route.snapshot.data['retourPaiement'] === true);
  readonly paymentState = signal<'attente' | 'confirme' | 'echec' | 'long'>('attente');
  readonly tab = signal<'historique' | 'factures'>('historique');
  cgv = false;
  waiver = false;
  private timer?: ReturnType<typeof setInterval>;

  constructor() {
    this.loadAccount();
    // Les packs gratuits ne sont pas proposés : seuls les achats payés via Stripe ajoutent des crédits.
    this.api.getCreditPacks().subscribe({ next: (packs) => this.packs.set(packs.filter((p) => p.amount > 0)), error: () => undefined });
    if (this.returning()) {
      this.followPayment();
    }
  }

  /**
   * Suit la commande par sa référence, pas par le solde : Stripe confirme souvent avant
   * le retour sur le site, et le solde a alors déjà augmenté quand la page s'ouvre.
   */
  private followPayment(): void {
    const reference = this.route.snapshot.queryParamMap.get('ref') ?? this.storedReference();
    if (!reference) {
      this.paymentState.set('long');
      return;
    }
    let tries = 0;
    const check = () => {
      tries++;
      this.api.getCreditCheckoutStatus(reference).subscribe({
        next: (status) => {
          if (status.status === 'PAYE') { this.paymentState.set('confirme'); this.tab.set('factures'); this.loadAccount(); this.stopFollowing(); }
          else if (status.status === 'ECHEC') { this.paymentState.set('echec'); this.stopFollowing(); }
          else if (tries >= 30) { this.paymentState.set('long'); this.stopFollowing(); }
        },
        error: () => { if (tries >= 30) { this.paymentState.set('long'); this.stopFollowing(); } }
      });
    };
    check();
    this.timer = setInterval(check, 2000);
  }

  private stopFollowing(): void {
    clearInterval(this.timer);
    try { sessionStorage.removeItem(PAYMENT_REFERENCE_KEY); } catch { /* stockage indisponible */ }
  }

  private storedReference(): string | null {
    try { return sessionStorage.getItem(PAYMENT_REFERENCE_KEY); } catch { return null; }
  }

  loadAccount(): void {
    this.api.getCreditAccount().subscribe({ next: (a) => this.account.set(a), error: () => undefined });
    this.api.getInvoices().subscribe({ next: (invoices) => this.invoices.set(invoices), error: () => undefined });
  }

  download(invoice: Invoice, format: 'pdf' | 'xml'): void {
    this.api.downloadInvoice(invoice.id, format).subscribe({
      next: (blob) => saveFile(blob, `Facture-${invoice.number}.${format}`),
      error: () => this.toasts.show(this.i18n.t('La facture n\'a pas pu être téléchargée.'), 'error')
    });
  }

  choose(pack: CreditPackOption): void {
    this.chosen.set(pack);
    this.cgv = false;
    this.waiver = false;
  }

  pay(pack: CreditPackOption): void {
    if (!this.cgv || !this.waiver) return;
    this.busy.set(true);
    this.api.startCreditCheckout(pack.id, this.cgv, this.waiver).subscribe({
      next: (checkout) => {
        try { sessionStorage.setItem(PAYMENT_REFERENCE_KEY, checkout.reference); } catch { /* stockage indisponible */ }
        window.location.assign(checkout.checkout_url);
      },
      error: (e) => {
        this.busy.set(false);
        this.toasts.show(this.i18n.t(this.paymentErrorMessage(e)), 'error');
      }
    });
  }

  private paymentErrorMessage(error: { status?: number; error?: { message?: string } }): string {
    if (error?.status === 401) return 'Votre session a expiré. Connectez-vous de nouveau.';
    if (error?.status === 403) return 'Les achats sont suspendus pour votre institution.';
    if (error?.status === 503) return 'Le paiement Stripe n’est pas configuré pour cet environnement.';
    if (error?.status === 502) return 'Stripe n’a pas pu créer la session de paiement. Vérifiez la configuration Stripe.';
    return 'Le paiement n\'a pas pu démarrer.';
  }

  ngOnDestroy(): void {
    clearInterval(this.timer);
  }
}
