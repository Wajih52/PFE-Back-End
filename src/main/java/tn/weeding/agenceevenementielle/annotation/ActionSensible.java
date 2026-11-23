package tn.weeding.agenceevenementielle.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface ActionSensible {
    // Vous pouvez y ajouter des paramètres si besoin plus tard
}