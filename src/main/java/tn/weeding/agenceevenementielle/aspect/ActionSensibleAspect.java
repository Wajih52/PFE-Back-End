package tn.weeding.agenceevenementielle.aspect;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Before;
import org.springframework.stereotype.Component;
import tn.weeding.agenceevenementielle.config.AuthenticationFacade;
import tn.weeding.agenceevenementielle.exceptions.CustomException;
import tn.weeding.agenceevenementielle.services.UtilisateurServiceInterface;

@Aspect
@Component
@RequiredArgsConstructor
public class ActionSensibleAspect {

    private final HttpServletRequest request;
    private final AuthenticationFacade authenticationFacade;
    private final UtilisateurServiceInterface utilisateurService;

    @Before("@annotation(tn.weeding.agenceevenementielle.annotation.ActionSensible)")
    public void verifierMotDePasse() {
        String motDePasseSaisi = request.getHeader("X-Confirm-Password");

        if (motDePasseSaisi == null || motDePasseSaisi.isBlank()) {
            throw new CustomException("Action refusée : Mot de passe de confirmation manquant.");
        }

        String username = authenticationFacade.getAuthentication().getName();

        if (!utilisateurService.verifierMotDePasseCourant(username, motDePasseSaisi)) {
            throw new CustomException("Action refusée : Mot de passe de confirmation incorrect.");
        }
    }
}