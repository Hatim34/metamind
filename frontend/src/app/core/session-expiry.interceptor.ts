import { HttpErrorResponse, HttpInterceptorFn } from '@angular/common/http';
import { inject, Injector } from '@angular/core';
import { catchError, throwError } from 'rxjs';
import { SessionService } from './session.service';

/**
 * Un jeton expiré (ou signé avec un ancien secret) fait échouer toutes les requêtes en 401.
 * Plutôt que de laisser des pages vides, on ferme la session et on renvoie vers la connexion.
 * Le service de session est lu au moment de l'erreur : il dépend lui-même du client HTTP.
 */
export const sessionExpiryInterceptor: HttpInterceptorFn = (request, next) => {
  const injector = inject(Injector);
  return next(request).pipe(
    catchError((error: unknown) => {
      const authenticated = request.headers.get('Authorization')?.startsWith('Bearer ') ?? false;
      if (error instanceof HttpErrorResponse && error.status === 401 && authenticated && !request.url.includes('/auth/')) {
        injector.get(SessionService).expire();
      }
      return throwError(() => error);
    })
  );
};
